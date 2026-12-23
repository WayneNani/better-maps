#include "testing/testing.hpp"

#include "map/framework.hpp"
#include "map/traffic_manager.hpp"

#include "traffxml/traff_model_xml.hpp"
#include "traffxml/traff_source.hpp"
#include "traffxml/traff_storage.hpp"

#include "routing/absent_regions_finder.hpp"
#include "routing/route.hpp"
#include "routing/router.hpp"
#include "routing/routing_helpers.hpp"
#include "routing/routing_session.hpp"

#include "storage/country_info_getter.hpp"

#include "indexer/classificator_loader.hpp"
#include "indexer/data_source.hpp"

#include "platform/platform.hpp"
#include "platform/platform_tests_support/async_gui_thread.hpp"
#include "platform/platform_tests_support/scoped_dir.hpp"

#include "geometry/mercator.hpp"
#include "geometry/rect2d.hpp"

#include "coding/internal/file_data.hpp"

#include "base/file_name_utils.hpp"
#include "base/logging.hpp"
#include "base/timer.hpp"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <future>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

namespace traffic_manager_tests
{
std::vector<traffxml::TraffSource *> GetSources(TrafficManager & manager)
{
  std::vector<traffxml::TraffSource *> sources;
  manager.RemoveTraffSourceIf([&sources](traffxml::TraffSource * source)
  {
    sources.push_back(source);
    return false;
  });
  return sources;
}

UNIT_TEST(Framework_SetTrafficHttpServer)
{
  Framework framework(FrameworkParams(false /* m_enableDiffs */));
  auto & manager = framework.GetTrafficManager();
  bool const oldEnabled = framework.LoadTrafficHttpEnabled();
  auto const oldUrl = framework.LoadTrafficHttpUrl();

  framework.SetTrafficHttpServer(false, "https://a.invalid/", "token-a");
  TEST(!framework.LoadTrafficHttpEnabled(), ());
  TEST_EQUAL(framework.LoadTrafficHttpUrl(), "https://a.invalid/", ());
  TEST(GetSources(manager).empty(), ());

  framework.SetTrafficHttpServer(true, "https://a.invalid/", "token-a");
  TEST(framework.LoadTrafficHttpEnabled(), ());
  auto const sources = GetSources(manager);
  TEST_EQUAL(sources.size(), 1, ());

  // Nothing changed: keep the source and its subscription.
  framework.SetTrafficHttpServer(true, "https://a.invalid/", "token-a");
  TEST_EQUAL(GetSources(manager), sources, ());

  framework.SetTrafficHttpServer(true, "https://b.invalid/", "token-b");
  TEST_EQUAL(framework.LoadTrafficHttpUrl(), "https://b.invalid/", ());
  TEST_EQUAL(GetSources(manager).size(), 1, ());

  framework.SetTrafficHttpServer(false, "https://b.invalid/", "");
  TEST(GetSources(manager).empty(), ());

  framework.SetTrafficHttpServer(oldEnabled, oldUrl, "");
}
std::string MapName(size_t i)
{
  return "Map" + std::to_string(i);
}

/// Returns a straight route, and counts how often it was asked for one.
class CountingRouter : public routing::IRouter
{
public:
  /// The index of the map the route is on.
  static size_t constexpr kRouteMap = 3;

  struct Counters
  {
    std::atomic<int> m_calculated = 0;
    std::atomic<bool> m_blocked = false;
  };

  explicit CountingRouter(Counters & counters) : m_counters(counters) {}

  std::string GetName() const override { return "counting"; }
  void ClearState() override {}
  void SetGuides(routing::GuidesTracks &&) override {}

  routing::RouterResultCode CalculateRoute(routing::Checkpoints const &, m2::PointD const &, bool,
                                           routing::RouterDelegate const &, routing::Route & route) override
  {
    ++m_counters.m_calculated;
    while (m_counters.m_blocked)
      std::this_thread::sleep_for(std::chrono::milliseconds(1));
    std::vector<m2::PointD> const path = {{0, 0}, {0, 1}, {0, 2}};
    route = routing::Route(GetName(), path.begin(), path.end(), 0 /* route id */);
    std::vector<routing::RouteSegment> segments;
    for (uint32_t i = 0; i < 2; ++i)
    {
      segments.emplace_back(routing::Segment(0, 0, i, true),
                            routing::turns::TurnItem(i + 1, routing::turns::CarDirection::None),
                            geometry::PointWithAltitude(path[i + 1], 0), routing::RouteSegment::RoadNameInfo());
      segments.back().SetDistancesAndTime(i + 1.0, i + 1.0, i + 1.0);
    }
    route.SetRouteSegments(std::move(segments));
    route.SetSubroteAttrs(std::vector<routing::Route::SubrouteAttrs>(
        {routing::Route::SubrouteAttrs({path.front(), 0}, {path.back(), 0}, 0, 2)}));
    route.SetCountries({MapName(kRouteMap)});
    return routing::RouterResultCode::NoError;
  }

  bool FindClosestProjectionToRoad(m2::PointD const &, m2::PointD const &, double, routing::EdgeProj &) override
  {
    return false;
  }

private:
  Counters & m_counters;
};

/// A traffic manager with a routing session, kMaps small maps, and one message with decoded segments in each of them.
class TrafficManagerTest
{
public:
  static size_t constexpr kMaps = 8;

  TrafficManagerTest() : m_dir("traffic_manager_test")
  {
    classificator::Load();
    for (size_t i = 0; i < kMaps; ++i)
    {
      auto const name = MapName(i);
      auto const path = base::JoinPath(m_dir.GetFullPath(), name + DATA_FILE_EXTENSION);
      TEST(base::CopyFileX(GetPlatform().ReadPathForFile("minsk-pass" DATA_FILE_EXTENSION), path), ());
      m_files.push_back(path);
      platform::LocalCountryFile file(m_dir.GetFullPath(), platform::CountryFile(name), 0 /* version */);
      file.SyncWithDisk();
      auto const result = m_dataSource.RegisterMap(file);
      TEST_EQUAL(result.second, MwmSet::RegResult::Success, ());
      m_mwmIds.push_back(result.first);
    }

    std::map<std::string, traffxml::TraffMessage> messages;
    for (size_t i = 0; i < kMaps; ++i)
    {
      auto message = MakeCongestion(MessageId(i));
      message.m_decoded[m_mwmIds[i]][{1, 0, 0}] = traffic::SpeedGroup::G1;
      messages.emplace(message.m_id, std::move(message));
    }
    Store(messages);

    RunInGui([this]
    {
      m_session = std::make_unique<routing::RoutingSession>();
      m_session->Init(nullptr /* pointCheckCallback */);
      m_session->SetRoutingSettings(routing::GetRoutingSettings(routing::VehicleType::Car));
      m_session->SetRouter(std::make_unique<CountingRouter>(m_counters), nullptr /* finder */);
      m_session->SetRoutingCallbacks([this](routing::Route const &, routing::RouterResultCode) { ++m_ready; },
                                     [this](routing::Route const &, routing::RouterResultCode) { ++m_ready; },
                                     nullptr /* needMoreMaps */, nullptr /* removeRoute */);
    });
    m_manager = std::make_unique<TrafficManager>(m_dataSource, [this]() -> storage::CountryInfoGetter const &
    { return *m_countryInfoGetter; }, [](std::string const &) { return std::string(); } /* countryParentNameGetter */,
                                                 [](m2::RectD const &)
    { return std::vector<MwmSet::MwmId>(); } /* getMwmsByRect */, 0 /* cache size */, *m_session);
  }

  ~TrafficManagerTest()
  {
    m_manager->Teardown();
    RunInGui([this]
    {
      m_session->SetChangeSessionStateCallback(nullptr);
      m_manager.reset();
      m_session.reset();
    });
    for (auto const & id : m_mwmIds)
      m_dataSource.DeregisterMap(id.GetInfo()->GetLocalFile().GetCountryFile());
    for (auto const & file : m_files)
      base::DeleteFileX(file);
    m_storage.Reset();
  }

  static std::string MessageId(size_t i) { return "test:message" + std::to_string(i); }

  static traffxml::TraffMessage MakeMessage(std::string const & id)
  {
    traffxml::TraffMessage message;
    message.m_id = id;
    message.m_receiveTime = message.m_updateTime = traffic::IsoTime::Now();
    message.m_expirationTime = traffic::IsoTime::SecondsFromNow(3600);
    return message;
  }

  static traffxml::TraffMessage MakeCongestion(std::string const & id)
  {
    auto message = MakeMessage(id);
    message.m_location.emplace();
    message.m_location->m_from.emplace();
    message.m_location->m_from->m_coordinates = {53.9, 27.5};
    message.m_location->m_to.emplace();
    message.m_location->m_to->m_coordinates = {53.9, 27.6};
    message.m_events.emplace_back();
    message.m_events.back().m_class = traffxml::EventClass::Congestion;
    message.m_events.back().m_type = traffxml::EventType::CongestionQueue;
    return message;
  }

  /// Writes the file which is read when traffic is enabled for the first time.
  void Store(std::map<std::string, traffxml::TraffMessage> const & messages)
  {
    pugi::xml_document document;
    traffxml::GenerateTraff(messages, document);
    TEST(m_storage.Save(document), ());
  }

  std::map<std::string, traffxml::TraffMessage> Load()
  {
    pugi::xml_document document;
    TEST(m_storage.Load(document), ());
    traffxml::TraffFeed feed;
    TEST(traffxml::ParseTraff(document, m_dataSource, feed), ());
    std::map<std::string, traffxml::TraffMessage> result;
    for (auto & message : feed)
      result.emplace(message.m_id, message);
    return result;
  }

  void RunInGui(std::function<void()> const & fn)
  {
    std::promise<void> done;
    GetPlatform().RunTask(Platform::Thread::Gui, [&]
    {
      fn();
      done.set_value();
    });
    done.get_future().wait();
  }

  /// Waits until nothing has happened for a while.
  void Settle()
  {
    int last = -1;
    for (int quiet = 0; quiet < 10;)
    {
      std::this_thread::sleep_for(std::chrono::milliseconds(20));
      RunInGui([] {});
      int const now = m_counters.m_calculated + m_ready;
      quiet = now == last ? quiet + 1 : 0;
      last = now;
    }
  }

  static bool WaitFor(std::function<bool()> const & condition)
  {
    base::Timer timer;
    while (!condition())
    {
      if (timer.ElapsedSeconds() > 30)
        return false;
      std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    return true;
  }

  void BuildRoute()
  {
    RunInGui([this]
    {
      m_session->BuildRoute(routing::Checkpoints(m2::PointD(0, 0), m2::PointD(0, 2)),
                            routing::RouterDelegate::kNoTimeout);
    });
    Settle();
    TakeRebuildCount();
  }

  /// Cancels the message of the map, i.e. the colouring of just this map changes.
  void CancelMessage(size_t map)
  {
    auto message = MakeMessage(MessageId(map) + ":cancel");
    message.m_cancellation = true;
    message.m_replaces.push_back(MessageId(map));
    m_manager->ReceiveFeed({message});
    Settle();
  }

  /// How often the route was rebuilt since the last call.
  int TakeRebuildCount()
  {
    int total = 0;
    RunInGui([&] { total = m_session->GetRebuildCountForTesting(); });
    int const result = total - m_lastRebuilds;
    m_lastRebuilds = total;
    return result;
  }

  size_t GetColoredMaps() const
  {
    traffic::AllMwmTrafficInfo coloring;
    m_session->CopyTraffic(coloring);
    return coloring.size();
  }

  platform::tests_support::AsyncGuiThread m_guiThread;
  platform::tests_support::ScopedDir m_dir;
  std::vector<std::string> m_files;
  traffxml::LocalStorage m_storage{"traffic.xml"};
  FrozenDataSource m_dataSource;
  std::unique_ptr<storage::CountryInfoGetter> m_countryInfoGetter =
      storage::CountryInfoReader::CreateCountryInfoGetter(GetPlatform());
  std::vector<MwmSet::MwmId> m_mwmIds;
  CountingRouter::Counters m_counters;
  std::atomic<int> m_ready = 0;
  int m_lastRebuilds = 0;
  std::unique_ptr<routing::RoutingSession> m_session;
  std::unique_ptr<TrafficManager> m_manager;
};

// Every update used to rebuild the route once per map, even if nothing had changed.
UNIT_CLASS_TEST(TrafficManagerTest, RebuildsRouteOnlyIfAffected)
{
  BuildRoute();
  m_manager->SetEnabled(true);
  Settle();
  TEST_EQUAL(GetColoredMaps(), kMaps, ());
  TEST_EQUAL(TakeRebuildCount(), 1, ("one rebuild for all maps"));

  CancelMessage(CountingRouter::kRouteMap + 1);
  TEST_EQUAL(GetColoredMaps(), kMaps - 1, ());
  TEST_EQUAL(TakeRebuildCount(), 0, ("not on the route"));

  CancelMessage(CountingRouter::kRouteMap);
  TEST_EQUAL(GetColoredMaps(), kMaps - 2, ());
  TEST_EQUAL(TakeRebuildCount(), 1, ("on the route"));

  m_manager->PurgeExpiredMessages();
  Settle();
  TEST_EQUAL(TakeRebuildCount(), 0, ("nothing has changed"));

  m_manager->SetEnabled(false);
  Settle();
  TEST_EQUAL(GetColoredMaps(), 0, ());
  TEST_EQUAL(TakeRebuildCount(), 0, ("the map of the route had no traffic any more"));

  m_manager->SetEnabled(true);
  Settle();
  TEST_EQUAL(GetColoredMaps(), kMaps - 2, ("everything is sent again"));
}

UNIT_CLASS_TEST(TrafficManagerTest, DisablingRestoresRoute)
{
  BuildRoute();
  m_manager->SetEnabled(true);
  Settle();
  TEST_EQUAL(TakeRebuildCount(), 1, ());
  m_manager->SetEnabled(false);
  Settle();
  TEST_EQUAL(GetColoredMaps(), 0, ());
  TEST_EQUAL(TakeRebuildCount(), 1, ());
}

// While a route is being calculated, its maps are not known yet: start again once.
UNIT_CLASS_TEST(TrafficManagerTest, RebuildsRouteWhileBuilding)
{
  m_manager->SetEnabled(true);
  Settle();
  m_counters.m_blocked = true;
  RunInGui([this]
  {
    m_session->BuildRoute(routing::Checkpoints(m2::PointD(0, 0), m2::PointD(0, 2)),
                          routing::RouterDelegate::kNoTimeout);
  });
  Settle();
  TakeRebuildCount();
  CancelMessage(CountingRouter::kRouteMap + 1);
  TEST_EQUAL(TakeRebuildCount(), 1, ());
  m_counters.m_blocked = false;
  Settle();
  TEST_EQUAL(m_counters.m_calculated, 2, ());
}

UNIT_CLASS_TEST(TrafficManagerTest, NoRouteNoRebuild)
{
  m_manager->SetEnabled(true);
  Settle();
  TEST_EQUAL(GetColoredMaps(), kMaps, ());
  TEST_EQUAL(m_counters.m_calculated, 0, ());
}

// Reading and writing the file takes long with many messages. The UI thread must neither do this nor wait for it.
UNIT_CLASS_TEST(TrafficManagerTest, StorageDoesNotBlock)
{
  std::map<std::string, traffxml::TraffMessage> messages;
  for (size_t i = 0; i < 5000; ++i)
  {
    auto message = MakeCongestion(MessageId(i));
    for (uint16_t segment = 0; segment < 2; ++segment)
      message.m_decoded[m_mwmIds[i % kMaps]][{static_cast<uint32_t>(i), segment, 0}] = traffic::SpeedGroup::G1;
    messages.emplace(message.m_id, std::move(message));
  }
  base::Timer timer;
  Store(messages);
  auto const writeMs = timer.ElapsedMilliseconds();
  timer.Reset();
  TEST_EQUAL(Load().size(), messages.size(), ());
  auto const readMs = timer.ElapsedMilliseconds();

  timer.Reset();
  m_manager->SetEnabled(true);
  auto const enableMs = timer.ElapsedMilliseconds();

  // Something the UI thread does often, and which needs the mutex.
  uint64_t longestMs = 0;
  base::Timer total;
  while (total.ElapsedMilliseconds() < 3 * (readMs + writeMs))
  {
    timer.Reset();
    std::set<MwmSet::MwmId> activeMwms;
    m_manager->GetActiveMwms(activeMwms);
    longestMs = std::max<uint64_t>(longestMs, timer.ElapsedMilliseconds());
    std::this_thread::sleep_for(std::chrono::milliseconds(1));
  }
  LOG(LINFO,
      ("MEASURE read", readMs, "ms, write", writeMs, "ms, enable", enableMs, "ms, longest wait", longestMs, "ms"));
  Settle();
  TEST_EQUAL(m_manager->GetMessageCache().size(), messages.size(), ());
  TEST_EQUAL(Load().size(), messages.size(), ());
  TEST_LESS(enableMs, readMs / 2, ());
  TEST_LESS(longestMs, writeMs, ());
}

// The server does not know which messages the app has kept from the last session: jams which were resolved while the
// app was closed are just missing in the first feed.
UNIT_CLASS_TEST(TrafficManagerTest, FullFeedRemovesOutdatedMessages)
{
  std::map<std::string, traffxml::TraffMessage> messages;
  auto const add = [&](size_t map, std::string const & origin)
  {
    auto message = MakeCongestion(MessageId(map));
    message.m_origin = origin;
    message.m_location->m_from->m_coordinates.m_lat += map * 0.001;
    message.m_decoded[m_mwmIds[map]][{1, 0, 0}] = traffic::SpeedGroup::G1;
    messages.emplace(message.m_id, message);
    return message;
  };
  auto current = add(0, "server");
  add(1, "server");
  add(2, "other server");
  add(3, "" /* app */);
  auto far = add(4, "server");
  far.m_location->m_from->m_coordinates.m_lon = 10;
  messages[far.m_id] = far;
  Store(messages);
  TEST_EQUAL(Load()[MessageId(1)].m_origin, "server", ());

  traffxml::FullFeedInfo info;
  info.m_origin = "server";
  info.m_area = {m2::RectD(mercator::FromLatLon(53, 27), mercator::FromLatLon(54, 28))};
  info.m_messageIds = {current.m_id};
  auto const isRemoved = [&]
  {
    auto const cache = m_manager->GetMessageCache();
    for (size_t map : {0, 2, 3, 4})
      TEST(cache.contains(MessageId(map)), (map));
    return !cache.contains(MessageId(1));
  };

  // Received before the file is read, and with a waiting message from an earlier subscription.
  auto waiting = messages[MessageId(1)];
  waiting.m_id = "test:waiting";
  m_manager->ReceiveFeed({waiting});
  m_manager->ReceiveFullFeed({current}, info);
  m_manager->SetEnabled(true);
  Settle();
  TEST(isRemoved(), ());
  TEST(!m_manager->GetMessageCache().contains(waiting.m_id), ());
  TEST_EQUAL(GetColoredMaps(), 4, ());

  // The usual order: the message is in the cache.
  auto again = messages[MessageId(1)];
  m_manager->ReceiveFeed({again});
  TEST(WaitFor([&] { return !isRemoved(); }), ());
  m_manager->ReceiveFullFeed({current}, info);
  TEST(WaitFor(isRemoved), ());
  Settle();
  TEST(!Load().contains(MessageId(1)), ());
}

// Messages received before the file was read are newer.
UNIT_CLASS_TEST(TrafficManagerTest, RestoreKeepsNewerMessages)
{
  auto cancellation = MakeMessage("test:cancel");
  cancellation.m_cancellation = true;
  cancellation.m_replaces.push_back(MessageId(0));
  m_manager->ReceiveFeed({cancellation});
  m_manager->SetEnabled(true);
  Settle();
  TEST_EQUAL(GetColoredMaps(), kMaps - 1, ());
  auto const stored = Load();
  TEST(!stored.contains(MessageId(0)), ());
  TEST(stored.contains(MessageId(1)), ());
}
}  // namespace traffic_manager_tests
