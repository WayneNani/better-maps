#include "map/traffic_manager.hpp"

#include "drape_frontend/drape_engine.hpp"
#include "drape_frontend/traffic_generator.hpp"
#include "drape_frontend/visual_params.hpp"

#include "indexer/ftypes_matcher.hpp"
#include "indexer/scales.hpp"

#include "geometry/distance_on_sphere.hpp"
#include "geometry/mercator.hpp"

#include "platform/platform.hpp"

#include "traffxml/traff_model_xml.hpp"

#include "base/assert.hpp"
#include "base/logging.hpp"

#include <algorithm>
#include <tuple>

using namespace std::chrono;

namespace
{
/**
 * Poll interval for traffic data
 */
auto constexpr kUpdateInterval = minutes(1);

/**
 * Purge interval for expired traffic messages
 */
auto constexpr kPurgeInterval = minutes(1);

auto constexpr kOutdatedDataTimeout = minutes(5) + kUpdateInterval;
auto constexpr kNetworkErrorTimeout = minutes(20);

auto constexpr kMaxRetriesCount = 5;

/**
 * Interval at which the Drape engine gets traffic updates while messages are being processed.
 */
auto constexpr kDrapeUpdateInterval = seconds(10);

/**
 * Interval at which the traffic observer gets traffic updates while messages are being processed.
 */
auto constexpr kObserverUpdateInterval = minutes(1);

/**
 * Interval at which the message cache file is updated while messages are being processed.
 */
auto constexpr kStorageUpdateInterval = minutes(1);

/**
 * File name at which traffic data is persisted.
 */
auto constexpr kTrafficXMLFileName = "traffic.xml";

/**
 * Threshold by which viewport or user position can change without requiring the nessage queue to
 * be resorted.
 */
auto constexpr kPositionThreshold = 1000.0;
}  // namespace

TrafficManager::TrafficManager(DataSource & dataSource, CountryInfoGetterFn countryInfoGetter,
                               const CountryParentNameGetterFn &countryParentNameGetter,
                               GetMwmsByRectFn const & getMwmsByRectFn, size_t maxCacheSizeBytes,
                               routing::RoutingSession & routingSession)
  : m_dataSource(dataSource)
  , m_countryInfoGetterFn(countryInfoGetter)
  , m_countryParentNameGetterFn(countryParentNameGetter)
  , m_getMwmsByRectFn(getMwmsByRectFn)
  , m_routingSession(routingSession)
  , m_currentDataVersion(0)
  , m_state(TrafficState::Disabled)
  , m_isRunning(true)
  , m_isPaused(false)
  , m_thread(&TrafficManager::ThreadRoutine, this)
{
  CHECK(m_getMwmsByRectFn != nullptr, ());
  GetPlatform().RunTask(Platform::Thread::Gui, [this]() {
    m_routingSession.SetChangeSessionStateCallback([this](routing::SessionState previous, routing::SessionState current) {
      OnChangeRoutingSessionState(previous, current);
    });
  });
}

TrafficManager::~TrafficManager()
{
#ifdef DEBUG
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    ASSERT(!m_isRunning, ());
  }
#endif
  // Sources may still be waiting for responses, which they pass on to this instance: destroy them first.
  std::lock_guard<std::mutex> lock(m_trafficSourceMutex);
  m_trafficSources.clear();
}

void TrafficManager::Teardown()
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (!m_isRunning)
      return;
    m_isRunning = false;
  }
  m_condition.notify_one();
  m_thread.join();
}

std::map<std::string, traffxml::TraffMessage> TrafficManager::GetMessageCache()
{
  std::lock_guard<std::mutex> lock(m_mutex);
  return m_messageCache;
}

TrafficManager::TrafficState TrafficManager::GetState() const
{
  return m_state;
}

void TrafficManager::SetStateListener(TrafficStateChangedFn const & onStateChangedFn)
{
  m_onStateChangedFn = onStateChangedFn;
}

void TrafficManager::SetEnabled(bool enabled)
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (enabled == IsEnabled())
       return;
    if (enabled)
    {
      if (!m_traffDecoder)
        // deferred decoder initialization (requires maps to be loaded)
        m_traffDecoder = make_unique<traffxml::DefaultTraffDecoder>(m_dataSource, m_countryInfoGetterFn,
                                                                    m_countryParentNameGetterFn);
      if (!m_storage && !IsTestMode())
      {
        m_storage = std::make_unique<traffxml::LocalStorage>(kTrafficXMLFileName);
        // Parsing the file takes a while: leave it to the worker thread.
        m_isRestorePending = true;
      }
      // Drape and the router have dropped everything when traffic was disabled.
      m_isUpdatePending = true;
      m_condition.notify_one();
    }
    ChangeState(enabled ? TrafficState::Enabled : TrafficState::Disabled);
    if (!enabled)
    {
      // Drape drops all colorings when traffic is disabled (see below).
      m_drapeColoring.clear();
      traffic::AllMwmTrafficInfo none;
      m_routingSession.OnTrafficInfoUpdated(traffic::UpdateColorings(m_observerColoring, none));
    }
  }

  m_drapeEngine.SafeCall(&df::DrapeEngine::EnableTraffic, enabled);

  if (enabled)
  {
    RecalculateSubscription(true);
    m_canSetMode = false;
  }
  else
  {
    Unsubscribe();
  }
}

void TrafficManager::Clear()
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);

    m_messageCache.clear();
    m_feedQueue.clear();
    m_isRestorePending = false;
    m_fullFeeds.clear();
  }
  OnTrafficDataUpdate();
}

void TrafficManager::DeleteMessage(const std::string & id)
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_messageCache.erase(id);
  }
  OnTrafficDataUpdate();
}

void TrafficManager::SetTrafficUpdateCallbackFn(TrafficUpdateCallbackFn && fn)
{
  m_trafficUpdateCallbackFn = std::move(fn);
}

void TrafficManager::SetDrapeEngine(ref_ptr<df::DrapeEngine> engine)
{
  std::lock_guard<std::mutex> lock(m_mutex);
  m_drapeEngine.Set(engine);
  // A new engine does not know anything yet.
  if (engine)
    SendToDrape(m_drapeColoring);
}

void TrafficManager::SetCurrentDataVersion(int64_t dataVersion)
{
  m_currentDataVersion = dataVersion;
}

void TrafficManager::OnMwmDeregistered(platform::LocalCountryFile const & countryFile)
{
  // TODO we don’t need this any more (called by Framework::OnMapDeregistered())
}

void TrafficManager::OnDestroySurface()
{
  Pause();
}

void TrafficManager::OnRecoverSurface()
{
  Resume();
}

void TrafficManager::OnChangeRoutingSessionState(routing::SessionState previous, routing::SessionState current)
{
  // TODO assert we’re running on the UI thread
  LOG(LINFO, ("Routing session state changed from", previous, "to", current));
  LOG(LINFO, ("Running on thread", std::this_thread::get_id()));

  m_routingSessionState = current;

  /*
   * Filter based on session state (see routing_callbacks.hpp for states and transitions).
   *
   * GetAllRegions() seems to get fresh data during build (presumably also rebuild), which will be
   * available on the next state transition (to RouteNotStarted or OnRoute) and remain unchanged
   * until the next route (re)build. Therefore, calling GetAllRegions() when new state is one of
   * RouteNotStarted, OnRoute or RouteNoFollowing, and clearing MWMs when the new state is
   * NoValidRoute, and ignoring all other transitions, should work for our purposes.
   * There may be cases where we first calculate the route, then subscribe to the regions and only
   * then get notified about a traffic problem on the route, requiring us to recalculate.
   */
  std::set<std::string> mwmNames;
  if (current == routing::SessionState::RouteNotStarted
      || current == routing::SessionState::OnRoute
      || current == routing::SessionState::RouteNoFollowing)
    /*
     * GetAllRegions() may block when run for the first time. This should happen during routing, so
     * the call here would always return cached results without blocking, causing no problems on the
     * UI thread.
     *
     * Note that this method is called before the state is updated internally, thus `GetAllRegions()`
     * and any other functions would still have `previous` as their state.
     */
    m_routingSession.GetAllRegions(mwmNames);
  else if (current == routing::SessionState::NoValidRoute)
    mwmNames.clear();
  else
    // for all other states, keep current set
    return;

  LOG(LINFO, ("Router MWMs:", mwmNames));

  std::set<MwmSet::MwmId> mwms;
  for (auto const & mwmName : mwmNames)
  {
    MwmSet::MwmId mwmId = m_dataSource.GetMwmIdByCountryFile(platform::CountryFile(mwmName));
    if (mwmId.IsAlive())
      mwms.insert(mwmId);
  }

  LOG(LINFO, ("MWM set:", mwms));

  {
    std::lock_guard<std::mutex> lock(m_mutex);

    if (mwms != m_activeRoutingMwms)
    {
      m_activeMwmsChanged = true;
      std::swap(mwms, m_activeRoutingMwms);

      if ((m_activeDrapeMwms.empty() && m_activePositionMwms.empty() && m_activeRoutingMwms.empty())
          || !IsEnabled() || IsInvalidState() || IsPausedAndNotRouting())
        return;

      m_condition.notify_one();
    }
  }
}

void TrafficManager::RecalculateSubscription(bool forceRenewal)
{
  if (!IsEnabled() || IsPausedAndNotRouting())
    return;

  if (m_currentModelView.second)
    UpdateViewport(m_currentModelView.first);
  if (m_currentPosition.second)
    UpdateMyPosition(m_currentPosition.first);

  {
    std::lock_guard<std::mutex> lock(m_mutex);

    /*
     * If UpdateViewport() or UpdateMyPosition() had changes, they would also have updated the
     * routing MWMs and reset m_activeMwmsChanged. If neither of them had changes and
     * m_activeMwmsChanged is true, it indicates changes in route MWMs which we need to process.
     * If `forceRenewal` is true, we set `m_activeMwmsChanged` to true in order to force renewal of
     * all subscriptions.
     */
    m_activeMwmsChanged |= forceRenewal;
    if (m_activeMwmsChanged)
    {
      if ((m_activeDrapeMwms.empty() && m_activePositionMwms.empty() && m_activeRoutingMwms.empty())
          || IsInvalidState())
        return;

      m_condition.notify_one();
    }
  }
}

void TrafficManager::Invalidate(MwmSet::MwmId const & mwmId)
{
  auto const mwmRect = mwmId.GetInfo()->m_bordersRect; // m2::RectD
  traffxml::TraffFeed invalidated;

  for (auto it = m_messageCache.begin(); it != m_messageCache.end(); )
  {
    if (!it->second.m_location)
    {
      it++;
      continue;
    }

    bool isInvalid = false;

    // invalidate if decoded location uses a previous version of the MWM
    for (auto const & [decodedMwmId, coloring] : it->second.m_decoded)
      if (decodedMwmId.GetInfo()->GetCountryName() == mwmId.GetInfo()->GetCountryName())
        isInvalid = true;

    // invalidate if bounding rect of reference points intersects with bounding rect of MWM
    if (!isInvalid)
    {
      m2::RectD locationRect;
      for (auto const & point : {it->second.m_location.value().m_from,
           it->second.m_location.value().m_via,
           it->second.m_location.value().m_at,
           it->second.m_location.value().m_to})
        if (point)
          locationRect.Add(mercator::FromLatLon(point.value().m_coordinates));
      isInvalid = locationRect.IsIntersect(mwmRect);
    }

    if (isInvalid)
    {
      traffxml::TraffMessage message(it->second);
      message.m_decoded.clear();
      invalidated.push_back(message);
      it = m_messageCache.erase(it);
    }
    else
      ++it;
  }

  if (!invalidated.empty())
  {
    m_feedQueue.insert(m_feedQueue.begin(), invalidated);
    m_condition.notify_one();
  }
}

void TrafficManager::UpdateActiveMwms(m2::RectD const & rect, std::vector<MwmSet::MwmId> & lastMwmsByRect,
                                      std::set<MwmSet::MwmId> & activeMwms)
{
  auto mwms = m_getMwmsByRectFn(rect);
  if (lastMwmsByRect == mwms)
    return;
  lastMwmsByRect = mwms;

  {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_activeMwmsChanged = true;
    activeMwms.clear();
    for (auto const & mwm : mwms)
      if (mwm.IsAlive())
        activeMwms.insert(mwm);

    if ((m_activeDrapeMwms.empty() && m_activePositionMwms.empty() && m_activeRoutingMwms.empty())
        || !IsEnabled() || IsInvalidState() || IsPausedAndNotRouting())
      return;

    m_condition.notify_one();
  }
}

void TrafficManager::UpdateMyPosition(MyPosition const & myPosition)
{
  // Side of square around |myPosition|. Every mwm which is covered by the square
  // will get traffic info.
  double constexpr kSquareSideM = 5000.0;
  m_currentPosition = {myPosition, true /* initialized */};

  if (!m_currentPositionLazy.second
      || (mercator::DistanceOnEarth(m_currentPositionLazy.first.m_position, myPosition.m_position) > kPositionThreshold))
  {
    m_isFeedQueueSortInvalid = true;
    m_currentPositionLazy = m_currentPosition;
  }

  if (!IsEnabled() || IsInvalidState() || IsPausedAndNotRouting())
    return;

  m2::RectD const rect = mercator::RectByCenterXYAndSizeInMeters(myPosition.m_position, kSquareSideM / 2.0);
  // Request traffic.
  UpdateActiveMwms(rect, m_lastPositionMwmsByRect, m_activePositionMwms);
}

void TrafficManager::UpdateViewport(ScreenBase const & screen)
{
  m_currentModelView = {screen, true /* initialized */};

  if (!m_currentModelViewLazy.second
      || (mercator::DistanceOnEarth(m_currentModelViewLazy.first.ClipRect().Center(), screen.ClipRect().Center()) > kPositionThreshold))
  {
    m_isFeedQueueSortInvalid = true;
    m_currentModelViewLazy = m_currentModelView;
  }

  if (!IsEnabled() || IsInvalidState() || IsPausedAndNotRouting())
    return;

  if (df::GetZoomLevel(screen.GetScale()) < df::kRoadClass0ZoomLevel)
    return;

  // Request traffic.
  UpdateActiveMwms(screen.ClipRect(), m_lastDrapeMwmsByRect, m_activeDrapeMwms);
}

void TrafficManager::SubscribeOrChangeSubscription()
{
  std::set<MwmSet::MwmId> activeMwms;

  if (m_activeMwmsChanged)
  {
    {
      std::lock_guard<std::mutex> lock(m_mutex);
      m_activeMwmsChanged = false;
      UniteActiveMwms(activeMwms);
    }

    {
      std::lock_guard<std::mutex> lock(m_trafficSourceMutex);
      for (auto & source : m_trafficSources)
        source->SubscribeOrChangeSubscription(activeMwms);
    }
  }
}

void TrafficManager::Unsubscribe()
{
  std::lock_guard<std::mutex> lock(m_trafficSourceMutex);
  for (auto & source : m_trafficSources)
    source->Unsubscribe();
}

bool TrafficManager::RestoreCache()
{
  ASSERT(m_storage, ("m_storage cannot be null"));

  traffxml::TraffFeed feed;
  {
    pugi::xml_document document;
    if (!m_storage->Load(document))
      LOG(LWARNING, ("Failed to reload cache from storage"));
    else if (!traffxml::ParseTraff(document, m_dataSource, feed))
      LOG(LWARNING, ("An error occurred parsing the cache file"));
  }

  auto const now = traffic::IsoTime::Now();
  std::erase_if(feed, [&now](traffxml::TraffMessage & message) { return message.IsExpired(now); });

  bool hasDecoded = false;
  traffxml::TraffFeed undecoded;
  std::lock_guard<std::mutex> lock(m_mutex);
  // Clear() was called while the file was parsed.
  if (!m_isRestorePending.exchange(false))
    return false;
  m_lastStorageUpdate = steady_clock::now();
  for (auto & message : feed)
  {
    // A full feed was received before the file was read.
    if (std::any_of(m_fullFeeds.begin(), m_fullFeeds.end(),
                    [&message](traffxml::FullFeedInfo const & info) { return info.IsOutdated(message); }))
      continue;

    // A map may have been replaced while the file was parsed.
    if (std::any_of(message.m_decoded.begin(), message.m_decoded.end(),
                    [](auto const & kv) { return !kv.first.GetInfo()->IsUpToDate(); }))
      message.m_decoded.clear();

    if (message.m_decoded.empty())
    {
      undecoded.push_back(std::move(message));
      continue;
    }
    hasDecoded = true;
    m_traffDecoder->RememberDecoded(message);
    auto id = message.m_id;
    m_messageCache.emplace(std::move(id), std::move(message));
  }
  if (!undecoded.empty())
  {
    m_feedQueue.insert(m_feedQueue.begin(), std::move(undecoded));
    m_isFeedQueueSortInvalid = true;
  }
  return hasDecoded;
}

void TrafficManager::SaveCache()
{
  // Files must be written in the order of the snapshots.
  std::lock_guard<std::mutex> storageLock(m_storageMutex);

  std::map<std::string, traffxml::TraffMessage> messages;
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    // The file is still needed.
    if (m_isRestorePending)
      return;
    messages = m_messageCache;
    m_lastStorageUpdate = steady_clock::now();
  }

  pugi::xml_document document;
  traffxml::GenerateTraff(messages, document);
  if (!m_storage->Save(document))
    LOG(LWARNING, ("Storing message cache to file failed."));
}

void TrafficManager::Poll()
{
  std::lock_guard<std::mutex> lock(m_trafficSourceMutex);
  for (auto & source : m_trafficSources)
    if (source->IsPollNeeded())
      source->Poll();
}

void TrafficManager::ReceiveFeed(traffxml::TraffFeed feed)
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_feedQueue.push_back(std::move(feed));
    m_isFeedQueueSortInvalid = true;
  }
  m_condition.notify_one();
}

void TrafficManager::ReceiveFullFeed(traffxml::TraffFeed feed, traffxml::FullFeedInfo info)
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    // Everything which is waiting is older than this feed.
    for (auto & waiting : m_feedQueue)
      std::erase_if(waiting, [&info](traffxml::TraffMessage const & message) { return info.IsOutdated(message); });
    m_feedQueue.push_back(std::move(feed));
    m_isFeedQueueSortInvalid = true;
    // The cache is left to the worker thread: it may be about to add an older message.
    m_fullFeeds.push_back(std::move(info));
  }
  m_condition.notify_one();
}

bool TrafficManager::RemoveOutdatedMessages()
{
  std::lock_guard<std::mutex> lock(m_mutex);
  if (m_fullFeeds.empty())
    return false;
  size_t const removed = std::erase_if(m_messageCache, [this](auto const & kv)
  {
    return std::any_of(m_fullFeeds.begin(), m_fullFeeds.end(),
                       [&kv](traffxml::FullFeedInfo const & info) { return info.IsOutdated(kv.second); });
  });
  m_fullFeeds.clear();
  LOG(LINFO, ("Removed", removed, "message(s) which are missing in a full feed"));
  return removed > 0;
}

void TrafficManager::RegisterSource(std::unique_ptr<traffxml::TraffSource> source)
{
  if (IsEnabled())
  {
    std::set<MwmSet::MwmId> activeMwms;

    {
      std::lock_guard<std::mutex> lock(m_mutex);
      UniteActiveMwms(activeMwms);
    }

    if (!activeMwms.empty())
      source->SubscribeOrChangeSubscription(activeMwms);
  }

  {
    std::lock_guard<std::mutex> lock(m_trafficSourceMutex);
    m_trafficSources.push_back(std::move(source));
  }

  m_isPollNeeded = IsEnabled();
}

void TrafficManager::PurgeExpiredMessages()
{
  PurgeExpiredMessagesImpl();
  OnTrafficDataUpdate();
}

bool TrafficManager::PurgeExpiredMessagesImpl()
{
  std::lock_guard<std::mutex> lock(m_mutex);
  bool result = false;
  LOG(LINFO, ("before:", m_messageCache.size(), "message(s)"));
  traffic::IsoTime now = traffic::IsoTime::Now();
  for (auto it = m_messageCache.begin(); it != m_messageCache.end(); )
  {
    if (it->second.IsExpired(now))
    {
      it = m_messageCache.erase(it);
      result = true;
    }
    else
      ++it;
  }
  LOG(LINFO, ("after:", m_messageCache.size(), "message(s)"));
  return result;
}

void TrafficManager::ConsolidateFeedQueue()
{
  std::lock_guard<std::mutex> lock(m_mutex);
  if (m_feedQueue.size() > 1)
    m_isFeedQueueSortInvalid = true;
  traffxml::ConsolidateFeeds(m_feedQueue);
}

void TrafficManager::SortFeed(traffxml::TraffFeed & feed)
{
  std::vector<ms::LatLon> locations;
  if (m_currentPositionLazy.second)
    locations.push_back(mercator::ToLatLon(m_currentPositionLazy.first.m_position));
  if (m_currentModelViewLazy.second)
    locations.push_back(mercator::ToLatLon(m_currentModelViewLazy.first.ClipRect().Center()));

  struct Key
  {
    int m_group;
    double m_distance;
    size_t m_index;
  };
  std::vector<Key> keys;
  keys.reserve(feed.size());
  for (size_t i = 0; i < feed.size(); ++i)
  {
    auto const & message = feed[i];
    // put messages first which decode quickly: cancellations, and updates with a known location
    Key key = {message.m_cancellation ? 0 : (m_traffDecoder->IsLocationKnown(message) ? 1 : 2), 0, i};
    // sort the others by shortest distance between reference point and position/viewport
    if (key.m_group == 2)
    {
      key.m_distance = 4.5e+7;
      // for simplification, we are skipping the via point
      for (auto const * point : {&message.m_location->m_from, &message.m_location->m_at, &message.m_location->m_to})
        for (auto const & location : locations)
          if (*point)
            key.m_distance = std::min(key.m_distance, ms::DistanceOnEarth((*point)->m_coordinates, location));
    }
    keys.push_back(key);
  }
  std::sort(keys.begin(), keys.end(), [](Key const & a, Key const & b)
  { return std::tie(b.m_group, b.m_distance, b.m_index) < std::tie(a.m_group, a.m_distance, a.m_index); });

  traffxml::TraffFeed sorted;
  sorted.reserve(feed.size());
  for (auto const & key : keys)
    sorted.push_back(std::move(feed[key.m_index]));
  feed = std::move(sorted);
}

void TrafficManager::DecodeFirstMessage()
{
  traffxml::TraffMessage message;
  {
    // Lock the mutex while iterating over the feed queue
    std::lock_guard<std::mutex> lock(m_mutex);
    // remove empty feeds from the beginning of the queue
    while (!m_feedQueue.empty() && m_feedQueue.front().empty())
      m_feedQueue.erase(m_feedQueue.begin());
    // if we have no more feeds, return (nothing to do)
    if (m_feedQueue.empty())
      return;
    if (m_isFeedQueueSortInvalid.exchange(false))
      SortFeed(m_feedQueue.front());
    // The first message is the last one in the feed, see SortFeed().
    message = std::move(m_feedQueue.front().back());
    m_feedQueue.front().pop_back();
    // if the feed has no more messages, erase it (eager erase, as an empty queue is used as a condition later)
    if (m_feedQueue.front().empty())
      m_feedQueue.erase(m_feedQueue.begin());
  }

  {
    std::lock_guard<std::mutex> lock(m_mutex);

    // check if message is actually newer
    auto it = m_messageCache.find(message.m_id);
    bool process = (it == m_messageCache.end());
    if (!process)
      process = (it->second.m_updateTime < message.m_updateTime);
    if (!process)
    {
      LOG(LINFO, ("message", message.m_id, "is already in cache, skipping"));
      return;
    }
  }

  LOG(LINFO, (" ", message.m_id, ":", message));
  m_traffDecoder->DecodeMessage(message);
  {
    std::lock_guard<std::mutex> lock(m_mutex);

    for (auto & replaced : message.m_replaces)
    {
      auto it = m_messageCache.find(replaced);
      if (it != m_messageCache.cend())
        m_messageCache.erase(it);
    }

    // store message in cache
    auto id = message.m_id;
    m_messageCache.insert_or_assign(std::move(id), std::move(message));
  }
  /*
   * TODO detect if we can do a quick update:
   *  - new message which does not replace any existing message
   *  - coloring “wins” over replaced message:
   *    - contains all the segments of the previous message (always true when location is the same)
   *    - speed groups are the same or lower as in previous message (always true when all members of
   *      traffic impact are unchanged or have worsened) – for this purpose, closure is considered
   *      lower than any other speed group
   *  In this case, run:
   *      traffxml::MergeGlobalSimpleColoring(message.m_decoded, globalColoring);
   *  Otherwise, set a flag indicating we need to process coloring in full.
   */
}

void TrafficManager::ThreadRoutine()
{
  // initially, treat last purge and drape/observer update as having just happened
  auto lastPurged = steady_clock::now();
  m_lastDrapeUpdate = steady_clock::now();
  m_lastObserverUpdate = steady_clock::now();

  while (WaitForRequest())
  {
    if (!IsEnabled() || IsPausedAndNotRouting())
    {
      ReleaseMapData();
      continue;
    }

    /*
     * Whether to call OnTrafficDataUpdate() at the end of the current round.
     * The logic may fail to catch cases in which the first message in queue replaces another
     * message without changing coloring. This would usually occur in a larger feed, where other
     * messages would likely require an announcement, making this a minor issue. A single round
     * (after a timeout) with no messages expired and an empty queue would not trigger an update.
     */
    bool hasUpdates = m_isUpdatePending.exchange(false);

    if (m_isRestorePending)
      hasUpdates |= RestoreCache();
    hasUpdates |= RemoveOutdatedMessages();

    if (!IsTestMode())
    {
      if (steady_clock::now() - lastPurged >= kPurgeInterval)
      {
        lastPurged = steady_clock::now();
        hasUpdates |= PurgeExpiredMessagesImpl();
      }

      LOG(LINFO, ("active MWMs changed:", m_activeMwmsChanged, ", poll needed:", m_isPollNeeded));

      // this is a no-op if active MWMs have not changed
      SubscribeOrChangeSubscription();

      /*
       * Poll sources if needed.
       * m_isPollNeeded may be set by WaitForRequest() and set/unset by SubscribeOrChangeSubscription().
       */
      if (m_isPollNeeded)
      {
        m_lastResponseTime = steady_clock::now();
        m_isPollNeeded = false;
        Poll();
      }
    }
    LOG(LINFO, (m_feedQueue.size(), "feed(s) in queue"));

    // consolidate feed queue (remove older messages in favor of newer ones)
    ConsolidateFeedQueue();
    hasUpdates |= !m_feedQueue.empty();

    // decode one message and add it to the cache
    DecodeFirstMessage();

    // The decoder keeps map data for the next message. Do not hold on to it while waiting.
    bool isWaiting = false;
    {
      std::lock_guard<std::mutex> lock(m_mutex);
      isWaiting = m_feedQueue.empty() || !IsEnabled() || IsPausedAndNotRouting();
    }
    if (isWaiting)
      ReleaseMapData();

    // set new coloring for MWMs
    // `m_mutex` is obtained inside the method, no need to do it here
    if (hasUpdates)
      OnTrafficDataUpdate();

    // check if conditions have changed, rerender if necessary
    bool rerenderNeeded = false;
    {
      std::lock_guard<std::mutex> lock(m_mutex);
      auto lastElapsed = m_conditionChangeTimes.upper_bound(traffic::IsoTime::Now());
      rerenderNeeded = (m_conditionChangeTimes.begin() != lastElapsed);
      if (rerenderNeeded)
        m_conditionChangeTimes.erase(m_conditionChangeTimes.begin(),
                                     m_conditionChangeTimes.upper_bound(traffic::IsoTime::Now()));
    }
    if (rerenderNeeded)
      Rerender();
  }
  ReleaseMapData();
  Unsubscribe();
}

void TrafficManager::ReleaseMapData()
{
  traffxml::TraffDecoder * decoder = nullptr;
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    decoder = m_traffDecoder.get();
  }
  // The decoder is only used by the worker thread, and lives as long as this instance.
  if (decoder)
    decoder->ReleaseMapData();
}

bool TrafficManager::WaitForRequest()
{
  std::unique_lock<std::mutex> lock(m_mutex);

  /*
   * if we got terminated, return false immediately
   * (don’t wait until sleep, we might not get much sleep if we’re busy processing a long feed)
   */
  if (!m_isRunning)
    return false;

  if (IsEnabled() && !IsPausedAndNotRouting())
  {
    // if we have feeds in the queue, return immediately
    if (!m_feedQueue.empty() || m_isRestorePending || m_isUpdatePending)
    {
      LOG(LINFO, ("feed queue not empty, returning immediately"));
      return true;
    }

    if (!IsTestMode())
    {
      // if update interval has elapsed, return immediately
      auto const currentTime = steady_clock::now();
      auto const passedSeconds = currentTime - m_lastResponseTime;
      if (passedSeconds >= kUpdateInterval)
      {
        LOG(LINFO, ("last response was", passedSeconds, "ago, returning immediately"));
        m_isPollNeeded = true;
        return true;
      }
    }
  }

  LOG(LINFO, ("nothing to do for now, waiting for timeout or notification"));
  bool const timeout = !m_condition.wait_for(lock, kUpdateInterval, [this]
  {
    // return false to continue waiting, true for any condition we want to process immediately
    // return immediately if we got terminated
    if (!m_isRunning)
      return true;
    // otherwise continue waiting if we are paused or disabled
    if (!IsEnabled() || m_isPaused)
      return false;
    return (m_activeMwmsChanged && !IsTestMode()) || !m_feedQueue.empty() || m_isRestorePending ||
           m_isUpdatePending;
  });

  // check again if we got terminated while waiting (or woken up because we got terminated)
  if (!m_isRunning)
    return false;

  // this works as long as wait timeout is at least equal to the poll interval
  if (IsEnabled() && !m_isPaused)
    m_isPollNeeded |= timeout;

  LOG(LINFO, ("enabled:", IsEnabled(), "timeout:", timeout, "active MWMs changed:", m_activeMwmsChanged,
      "test mode:", IsTestMode()));
  return true;
}

void TrafficManager::Rerender()
{
  m_drapeEngine.SafeCall(&df::DrapeEngine::RegenerateTraffic);
}

void TrafficManager::OnTrafficDataUpdate()
{
  bool feedQueueEmpty = false;

  {
    std::lock_guard<std::mutex> lock(m_mutex);
    feedQueueEmpty = m_feedQueue.empty();
  }
  // Whether to notify the Drape engine of the update.
  bool notifyDrape = (feedQueueEmpty);

  // Whether to notify the observer of the update.
  bool notifyObserver = (feedQueueEmpty);

  // Whether to update the cache file.
  bool updateStorage = (feedQueueEmpty);

  if (!feedQueueEmpty)
  {
    auto const currentTime = steady_clock::now();
    auto const drapeAge = currentTime - m_lastDrapeUpdate;
    auto const storageAge = currentTime - m_lastStorageUpdate;
    /*
     * TODO introduce “update pending“ flags, similar to assessment tool, to prevent backlogs?
     * Less critical here, as updates happen every 10 seconds to 1 minute, not after every message
     */
    notifyDrape = (drapeAge >= kDrapeUpdateInterval);
    updateStorage = (storageAge >= kStorageUpdateInterval);
    if (!IsObserverInhibited())
    {
      /*
       * To avoid resetting the route over and over again while building, inhibit periodic updates
       * to the router while a route is being built. Periodic updates will resume once the route is
       * fully built. During route calculation, traffic updates are sent only if the queue is empty.
       * TODO test this with TMC, where messages arrive one by one, or in short bursts, and the
       * queue may run empty multiple times while a route is being calculated.
       */
      auto const observerAge = currentTime - m_lastObserverUpdate;
      notifyObserver = (observerAge >= kObserverUpdateInterval);
    }
  }

  if (!m_storage || IsTestMode())
    updateStorage = false;

  if (updateStorage)
    SaveCache();

  if (m_trafficUpdateCallbackFn)
    m_trafficUpdateCallbackFn.value()(feedQueueEmpty);

  if (!notifyDrape && !notifyObserver)
    return;

  LOG(LINFO, ("Announcing traffic update, notifyDrape:", notifyDrape, "notifyObserver:", notifyObserver));

  /*
   * Keep the lock until everything is sent: this method can run on multiple threads, and updates must arrive in the
   * order in which they were calculated. Sending is just posting messages.
   */
  std::lock_guard<std::mutex> lock(m_mutex);
  // Disabled in the meantime, i.e. SetEnabled() has already taken back everything.
  if (!IsEnabled())
    return;

  /*
   * TODO introduce a flag to indicate we need to fully reprocess coloring, skip if it is false.
   * The flag would get set when messages get deleted (including any clear/purge operations),
   * or when a new message is added without indicating a simplified update in `DecodeFirstMessage()`.
   * When we reprocess coloring in full (the block below), reset this flag.
   */
  traffic::TrafficInfo::GlobalColoring globalColoring;
  for (auto const & [id, message] : m_messageCache)
    traffxml::MergeGlobalSimpleColoring(message.m_decoded, message.GetCondition(), globalColoring);

  traffic::AllMwmTrafficInfo updated;
  for (auto & [mwmId, coloring] : globalColoring)
    // The MWM may have been deleted or replaced after decoding.
    if (mwmId.IsAlive() && !mwmId.GetInfo()->GetCountryName().starts_with(WORLD_FILE_NAME))
      updated.emplace(mwmId, std::make_shared<traffic::TrafficInfo::Coloring const>(std::move(coloring)));

  if (notifyDrape)
  {
    auto const changes = traffic::UpdateColorings(m_drapeColoring, updated);
    LOG(LINFO, ("New coloring of", changes.size(), "MWMs for Drape,", updated.size(), "MWMs with traffic"));
    SendToDrape(changes);
    m_lastDrapeUpdate = steady_clock::now();

    // rebuild condition change times from cache
    auto const currentTime = traffic::IsoTime::Now();
    m_conditionChangeTimes.clear();
    for (auto const & [id, message] : m_messageCache)
    {
      if (message.m_startTime && (message.m_startTime.value() > currentTime))
        m_conditionChangeTimes.insert(message.m_startTime.value());
      if (message.m_endTime && (message.m_endTime.value() > currentTime))
        m_conditionChangeTimes.insert(message.m_endTime.value());
    }
  }

  if (notifyObserver)
  {
    auto changes = traffic::UpdateColorings(m_observerColoring, updated);
    LOG(LINFO, ("New coloring of", changes.size(), "MWMs for routing"));
    m_routingSession.OnTrafficInfoUpdated(std::move(changes));
    m_lastObserverUpdate = steady_clock::now();
  }
}

void TrafficManager::SendToDrape(traffic::AllMwmTrafficInfo const & changes)
{
  for (auto const & [mwmId, coloring] : changes)
  {
    /*
     * TODO calling ClearTrafficCache before UpdateTraffic is a workaround for a bug in the
     * Drape engine: some segments found in the old coloring but not in the new one may get
     * left behind. This was not a problem for MapsWithMe as the set of segments never
     * changed, but is an issue wherever the segment set is dynamic. Workaround is to clear
     * before sending an update. Ultimately, the processing logic for UpdateTraffic needs to
     * be fixed.
     * See https://codeberg.org/comaps/comaps/issues/5515
     */
    m_drapeEngine.SafeCall(&df::DrapeEngine::ClearTrafficCache, static_cast<MwmSet::MwmId const &>(mwmId));
    if (coloring)
    {
      traffic::TrafficInfo const info(mwmId, traffic::TrafficInfo::Coloring(*coloring));
      m_drapeEngine.SafeCall(&df::DrapeEngine::UpdateTraffic, info);
    }
  }
}

void TrafficManager::GetActiveMwms(std::set<MwmSet::MwmId> & activeMwms)
{
  std::lock_guard<std::mutex> lock(m_mutex);
  UniteActiveMwms(activeMwms);
}

void TrafficManager::UniteActiveMwms(std::set<MwmSet::MwmId> & activeMwms) const
{
  activeMwms.insert(m_activeDrapeMwms.cbegin(), m_activeDrapeMwms.cend());
  activeMwms.insert(m_activePositionMwms.cbegin(), m_activePositionMwms.cend());
  activeMwms.insert(m_activeRoutingMwms.cbegin(), m_activeRoutingMwms.cend());
}

bool TrafficManager::IsEnabled() const
{
  return m_state != TrafficState::Disabled;
}

void TrafficManager::SetHttpTraffSource(bool enabled, std::string url, std::string token)
{
  if (IsTestMode())
    return;

  {
    std::lock_guard<std::mutex> lock(m_trafficSourceMutex);

    for (auto it = m_trafficSources.begin(); it != m_trafficSources.end(); )
      if (traffxml::HttpTraffSource* httpSource = dynamic_cast<traffxml::HttpTraffSource*>(it->get()))
      {
        httpSource->Close();
        it = m_trafficSources.erase(it);
      }
      else
        ++it;
  }
  if (enabled)
    traffxml::HttpTraffSource::Create(*this, url, token);
}

void TrafficManager::RemoveTraffSourceIf(const std::function<bool(traffxml::TraffSource *)> &pred)
{
  std::lock_guard<std::mutex> lock(m_trafficSourceMutex);

  for (auto it = m_trafficSources.begin(); it != m_trafficSources.end(); )
    if (pred(it->get()))
      it = m_trafficSources.erase(it);
    else
      ++it;
}

bool TrafficManager::IsInvalidState() const
{
  return m_state == TrafficState::NetworkError;
}

void TrafficManager::ChangeState(TrafficState newState)
{
  if (m_state == newState)
    return;

  m_state = newState;

  GetPlatform().RunTask(Platform::Thread::Gui, [this, newState]()
  {
    if (m_onStateChangedFn != nullptr)
      m_onStateChangedFn(newState);
  });
}

void TrafficManager::OnEnterForeground()
{
  Resume();
}

void TrafficManager::OnEnterBackground()
{
  Pause();
}

void TrafficManager::Pause()
{
  m_isPaused = true;
}

void TrafficManager::Resume()
{
  if (!m_isPaused)
    return;

  m_isPaused = false;
  RecalculateSubscription(false);
}

void TrafficManager::SetSimplifiedColorScheme(bool simplified)
{
  m_hasSimplifiedColorScheme = simplified;
  m_drapeEngine.SafeCall(&df::DrapeEngine::SetSimplifiedTrafficColors, simplified);
}

void TrafficManager::SetTestMode()
{
  if (!m_canSetMode)
  {
    LOG(LWARNING, ("Mode cannot be set once the traffic manager has been enabled"));
    return;
  }
  m_mode = Mode::Test;
}

std::string DebugPrint(TrafficManager::TrafficState state)
{
  switch (state)
  {
  case TrafficManager::TrafficState::Disabled: return "Disabled";
  case TrafficManager::TrafficState::Enabled: return "Enabled";
  case TrafficManager::TrafficState::WaitingData: return "WaitingData";
  case TrafficManager::TrafficState::Outdated: return "Outdated";
  case TrafficManager::TrafficState::NoData: return "NoData";
  case TrafficManager::TrafficState::NetworkError: return "NetworkError";
  case TrafficManager::TrafficState::ExpiredData: return "ExpiredData";
  case TrafficManager::TrafficState::ExpiredApp: return "ExpiredApp";
  default: ASSERT(false, ("Unknown state"));
  }
  return "Unknown";
}
