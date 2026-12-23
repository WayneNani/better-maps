#include "traffxml/traff_source.hpp"

#include "traffxml/traff_model_xml.hpp"
#include "traffxml/traff_storage.hpp"

#include "coding/hex.hpp"
#include "coding/sha1.hpp"

#include "geometry/rect2d.hpp"

#include "platform/platform.hpp"

#include "base/string_utils.hpp"

#include <algorithm>
#include <exception>
#include <functional>
#include <thread>
#include <utility>
#include <vector>

namespace traffxml {
TraffSource::TraffSource(TraffSourceManager & manager)
  : m_manager(manager)
{}

void TraffSource::SubscribeOrChangeSubscription(std::set<MwmSet::MwmId> & mwms)
{
  /*
   * Without any MWMs, there is nothing to ask for, and an empty filter list would mean everything. This is the case on
   * startup: the GUI thread sets the viewport only after everything else, such as the access token, has been set up.
   */
  if (mwms.empty())
    return;

  std::lock_guard<std::mutex> lock(m_mutex);
  if (!IsSubscribed())
    Subscribe(mwms);
  else
    ChangeSubscription(mwms);
}

std::string TraffSource::GetMwmFilters(std::set<MwmSet::MwmId> & mwms)
{
  auto rects = GetMwmRects(mwms);
  return traffxml::FiltersToXml(rects);
}

std::vector<m2::RectD> TraffSource::GetMwmRects(std::set<MwmSet::MwmId> const & mwms)
{
  std::vector<m2::RectD> rects;
  for (auto const & mwmId : mwms)
    rects.push_back(mwmId.GetInfo()->m_bordersRect);
  return rects;
}

void MockTraffSource::Create(TraffSourceManager & manager)
{
  std::unique_ptr<MockTraffSource> source = std::unique_ptr<MockTraffSource>(new MockTraffSource(manager));
  manager.RegisterSource(std::move(source));
}

MockTraffSource::MockTraffSource(TraffSourceManager & manager)
  : TraffSource(manager)
{}

void MockTraffSource::Subscribe(std::set<MwmSet::MwmId> & mwms)
{
  std::string filterList = GetMwmFilters(mwms);
  LOG(LINFO, ("Would subscribe to:\n", filterList));
  m_subscriptionId = "placeholder_subscription_id";
  m_nextRequestTime = std::chrono::steady_clock::now(); // would be in the future if we got a feed here
}

void MockTraffSource::ChangeSubscription(std::set<MwmSet::MwmId> & mwms)
{
  if (!IsSubscribed())
    return;
  std::string filterList = GetMwmFilters(mwms);
  LOG(LINFO, ("Would change subscription", m_subscriptionId, "to:\n", filterList));
  m_nextRequestTime = std::chrono::steady_clock::now(); // would be in the future if we got a feed here
}

void MockTraffSource::Unsubscribe()
{
  std::lock_guard<std::mutex> lock(m_mutex);
  if (!IsSubscribed())
    return;
  LOG(LINFO, ("Would unsubscribe from", m_subscriptionId));
  m_subscriptionId.clear();
}

bool MockTraffSource::IsPollNeeded()
{
  return m_nextRequestTime.load() <= std::chrono::steady_clock::now();
}

void MockTraffSource::Poll()
{
  //std::string fileName("test_data/traff/PL-A18-Krzyzowa-Lipiany.xml");
  std::string fileName("test_data/traff/PL-A18-Krzyzowa-Lipiany-bidir.xml");
  //std::string fileName("test_data/traff/LT-A1-Vezaiciai-Endriejavas.xml");
  traffxml::LocalStorage storage(fileName);
  pugi::xml_document document;
  auto const load_result = storage.Load(document);
  if (!load_result)
    return;

  m_lastRequestTime = std::chrono::steady_clock::now();
  std::setlocale(LC_ALL, "en_US.UTF-8");
  traffxml::TraffFeed feed;
  if (traffxml::ParseTraff(document, std::nullopt /* dataSource */, feed))
  {
    m_lastResponseTime = std::chrono::steady_clock::now();
    m_nextRequestTime = std::chrono::steady_clock::now() + m_updateInterval;
    m_lastAvailability = Availability::IsAvailable;
    m_manager.ReceiveFeed(feed);
  }
  else
  {
    LOG(LWARNING, ("An error occurred parsing the TraFF feed"));
    m_lastAvailability = Availability::Error;
    /*
     * TODO how should we deal with future requests?
     * Static files usually don’t change.
     */
    m_nextRequestTime = std::chrono::steady_clock::now() + m_updateInterval;
  }
}

void PrepareHttpRequest(platform::HttpClient & request, std::string const & token, std::string data)
{
  request.SetBodyData(std::move(data), "application/xml");
  // better-maps: device token of services/traff-server. Never logged.
  if (!token.empty())
    request.SetRawHeader("Authorization", "Bearer " + token);
}

TraffResponse HttpPost(std::string const & url, std::string const & token, std::string data)
{
  platform::HttpClient request(url);
  PrepareHttpRequest(request, token, std::move(data));

  if (!request.RunHttpRequest() || request.ErrorCode() != 200)
  {
    TraffResponse result;
    result.m_status = ResponseStatus::InternalError;
    return result;
  }

  LOG(LDEBUG, ("Got response, status", request.ErrorCode()));

  TraffResponse result = ParseResponse(request.ServerResponse());
  return result;
}

std::string MakeUnsubscribeRequest(std::string const & subscriptionId)
{
  return "<request operation=\"UNSUBSCRIBE\" subscription_id=\"" + subscriptionId + "\"/>";
}

std::string MakeOrigin(std::string const & url)
{
  auto const hash = coding::SHA1::CalculateForString(url);
  return "http:" + strings::MakeLowerCase(ToHex(hash.data(), hash.size()));
}

void HttpTraffSource::Create(TraffSourceManager & manager, std::string const & url, std::string const & token)
{
  std::unique_ptr<HttpTraffSource> source =
      std::unique_ptr<HttpTraffSource>(new HttpTraffSource(manager, url, token));
  manager.RegisterSource(std::move(source));
}

HttpTraffSource::HttpTraffSource(TraffSourceManager & manager, std::string const & url, std::string const & token)
  : TraffSource(manager)
  , m_url(url)
  , m_origin(MakeOrigin(url))
  , m_token(token)
{
  m_link->m_source = this;
}

HttpTraffSource::~HttpTraffSource()
{
  Unlink();
}

HttpTraffSource::PostFn HttpTraffSource::GetPostFn() const
{
  return [url = m_url, token = m_token](std::string const & data) { return HttpPost(url, token, data); };
}

void HttpTraffSource::SendRequest(std::string && data, ResponseHandler handler, std::vector<m2::RectD> && area)
{
  LOG(LDEBUG, ("Sending request:\n", data));

  m_lastRequestTime = std::chrono::steady_clock::now();
  // Do not send another request while waiting for the response, which will set the time again.
  m_nextRequestTime = std::chrono::steady_clock::now() + m_updateInterval;

  // The source may be destroyed before the request completes: do not capture `this`.
  RunAsync([link = m_link, post = GetPostFn(), data = std::move(data), handler,
            area = std::move(area)]()
  {
    // Nobody catches exceptions on this thread, they would terminate the app.
    TraffResponse response;
    try
    {
      response = post(data);
    }
    catch (std::exception const & e)
    {
      LOG(LWARNING, ("Request failed:", e.what()));
      response = {};
      response.m_status = ResponseStatus::InternalError;
    }

    try
    {
      response.m_requestedArea = area;
      {
        std::lock_guard<std::mutex> lock(link->m_mutex);
        if (link->m_source)
        {
          (link->m_source->*handler)(response);
          return;
        }
      }

      LOG(LDEBUG, ("Source was closed, ignoring response"));
      if (handler == &HttpTraffSource::OnSubscribeResponse && !response.m_subscriptionId.empty())
        post(MakeUnsubscribeRequest(response.m_subscriptionId));
    }
    catch (std::exception const & e)
    {
      LOG(LWARNING, ("Cannot process response:", e.what()));
    }
  });
}

void HttpTraffSource::Unlink()
{
  std::lock_guard<std::mutex> lock(m_link->m_mutex);
  m_link->m_source = nullptr;
}

void HttpTraffSource::RunAsync(std::function<void()> && task)
{
  threads::SimpleThread thread(std::move(task));
  thread.detach();
}

std::chrono::steady_clock::duration HttpTraffSource::GetPollInterval() const
{
  std::chrono::steady_clock::duration interval = m_updateInterval;
  uint32_t const timeout = m_timeout;
  if (timeout > 0)
    // poll well before the service considers the subscription inactive
    interval = std::min(interval, std::chrono::duration_cast<std::chrono::steady_clock::duration>(
                                      std::chrono::seconds(timeout)) / 2);
  return interval;
}

std::chrono::steady_clock::duration HttpTraffSource::GetRetryInterval() const
{
  std::chrono::steady_clock::duration interval = std::chrono::seconds(30);
  for (int i = 1; i < m_retriesCount && interval < m_updateInterval; ++i)
    interval *= 2;
  return std::min<std::chrono::steady_clock::duration>(interval, m_updateInterval);
}

void HttpTraffSource::Close()
{
  // From now on, a new subscription is cancelled by the task which receives the response.
  Unlink();

  std::string data;
  {
    std::lock_guard<std::mutex> lock(m_mutex);

    if (m_subscriptionId.empty())
      return;
    data = MakeUnsubscribeRequest(m_subscriptionId);
    m_subscriptionId.clear();
  }

  SendRequest(std::move(data), &HttpTraffSource::OnUnsubscribeResponse);
}

void HttpTraffSource::Subscribe(std::set<MwmSet::MwmId> & mwms)
{
  std::string data = "<request operation=\"SUBSCRIBE\">\n<filter_list>\n"
      + GetMwmFilters(mwms)
      + "</filter_list>\n"
      + "</request>";

  m_isSubscribePending = true;
  m_isSubscriptionOutdated = false;
  SendRequest(std::move(data), &HttpTraffSource::OnSubscribeResponse, GetMwmRects(mwms));
}

void HttpTraffSource::SubscribeToActiveMwms()
{
  // retrieve MWMs before locking, as this locks the manager
  std::set<MwmSet::MwmId> mwms;
  m_manager.GetActiveMwms(mwms);

  std::lock_guard<std::mutex> lock(m_mutex);
  if (IsSubscribed() || m_isSubscribePending)
    return;
  if (mwms.empty())
  {
    LOG(LDEBUG, ("No active MWMs, not subscribing yet"));
    return;
  }
  Subscribe(mwms);
}

void HttpTraffSource::OnSubscriptionUnknown()
{
  {
    std::lock_guard<std::mutex> lock(m_mutex);
    LOG(LWARNING, ("Subscription", m_subscriptionId, "unknown to service, subscribing again"));
    m_subscriptionId.clear();
  }
  if (++m_unknownSubscriptionCount == 1)
    SubscribeToActiveMwms();
  else
    // The new subscription did not work either. Do not keep the service busy, retry with a later poll.
    OnResponseFailed(ResponseStatus::SubscriptionUnknown);
}

void HttpTraffSource::OnResponseOk()
{
  m_lastResponseTime = std::chrono::steady_clock::now();
  m_nextRequestTime = std::chrono::steady_clock::now() + GetPollInterval();
  m_retriesCount = 0;
  m_lastAvailability = Availability::IsAvailable;
}

void HttpTraffSource::OnResponseFailed(ResponseStatus status)
{
  m_lastResponseTime = std::chrono::steady_clock::now();
  switch (status)
  {
  case ResponseStatus::NotCovered:
    m_lastAvailability = Availability::NotCovered;
    // no point in trying again soon (unless the set of active MWMs changes)
    m_nextRequestTime = std::chrono::steady_clock::now() + m_updateInterval;
    break;
  case ResponseStatus::SubscriptionRejected:
    m_lastAvailability = Availability::SubscriptionRejected;
    m_nextRequestTime = std::chrono::steady_clock::now() + m_updateInterval;
    break;
  default:
    m_lastAvailability = Availability::Error;
    ++m_retriesCount;
    m_nextRequestTime = std::chrono::steady_clock::now() + GetRetryInterval();
  }
}

void HttpTraffSource::OnFeedReceived(TraffFeed & feed, std::vector<m2::RectD> const & fullFeedArea)
{
  OnResponseOk();
  m_unknownSubscriptionCount = 0;
  for (auto & message : feed)
    message.m_origin = m_origin;
  if (fullFeedArea.empty())
  {
    m_manager.ReceiveFeed(std::move(feed));
    return;
  }

  FullFeedInfo info;
  info.m_origin = m_origin;
  info.m_area = fullFeedArea;
  for (auto const & message : feed)
    info.m_messageIds.insert(message.m_id);
  m_manager.ReceiveFullFeed(std::move(feed), std::move(info));
}

void HttpTraffSource::OnSubscribeResponse(TraffResponse & response)
{
  if (response.m_status == ResponseStatus::Ok
      || response.m_status == ResponseStatus::PartiallyCovered)
  {
    if (response.m_subscriptionId.empty())
    {
      LOG(LWARNING, ("Server replied with", response.m_status, "but subscription ID is empty; ignoring"));
      {
        std::lock_guard<std::mutex> lock(m_mutex);
        m_isSubscribePending = false;
      }
      OnResponseFailed(ResponseStatus::Invalid);
    }
    else
    {
      {
        std::lock_guard<std::mutex> lock(m_mutex);
        m_isSubscribePending = false;
        m_subscriptionId = response.m_subscriptionId;
      }
      m_timeout = response.m_timeout;
      /*
       * The feed has all messages for the area, unless the service covers just a part of it. If there are no messages at
       * all, the service may just have been started, or it delivers them with the first poll.
       */
      if (response.m_feed && !response.m_feed.value().empty())
        OnFeedReceived(response.m_feed.value(), response.m_status == ResponseStatus::Ok ? response.m_requestedArea
                                                                                        : std::vector<m2::RectD>());
      else
      {
        OnResponseOk();
        Poll();
      }
    }
  }
  else
  {
    LOG(LWARNING, ("Subscribe request failed:", response.m_status));
    {
      std::lock_guard<std::mutex> lock(m_mutex);
      m_isSubscribePending = false;
    }
    OnResponseFailed(response.m_status);
  }
}

void HttpTraffSource::ChangeSubscription(std::set<MwmSet::MwmId> & mwms)
{
  std::string data = "<request operation=\"SUBSCRIPTION_CHANGE\" subscription_id=\"" + m_subscriptionId + "\">\n"
      + "<filter_list>\n"
      + GetMwmFilters(mwms)
      + "</filter_list>\n"
      + "</request>";

  m_isSubscriptionOutdated = false;
  SendRequest(std::move(data), &HttpTraffSource::OnChangeSubscriptionResponse);
}

void HttpTraffSource::OnChangeSubscriptionResponse(TraffResponse & response)
{
  if (response.m_status == ResponseStatus::Ok
      || response.m_status == ResponseStatus::PartiallyCovered)
  {
    if (response.m_timeout > 0)
      m_timeout = response.m_timeout;
    m_unknownSubscriptionCount = 0;
    if (response.m_feed && !response.m_feed.value().empty())
      OnFeedReceived(response.m_feed.value());
    else
    {
      OnResponseOk();
      Poll();
    }
  }
  else if (response.m_status == ResponseStatus::SubscriptionUnknown)
    OnSubscriptionUnknown();
  else
  {
    LOG(LWARNING, ("Change Subscription request failed:", response.m_status));
    {
      std::lock_guard<std::mutex> lock(m_mutex);
      m_isSubscriptionOutdated = true;
    }
    OnResponseFailed(response.m_status);
  }
}

void HttpTraffSource::Unsubscribe()
{
  std::string data;
  {
    std::lock_guard<std::mutex> lock(m_mutex);

    if (m_subscriptionId.empty())
      return;
    data = MakeUnsubscribeRequest(m_subscriptionId);
    // Not when the response arrives: there may be a new subscription by then.
    m_subscriptionId.clear();
  }

  SendRequest(std::move(data), &HttpTraffSource::OnUnsubscribeResponse);
}

void HttpTraffSource::OnUnsubscribeResponse(TraffResponse & response)
{
  if (response.m_status != ResponseStatus::Ok
      && response.m_status != ResponseStatus::SubscriptionUnknown)
  {
    LOG(LWARNING, ("Unsubscribe returned", response.m_status));
  }
}

bool HttpTraffSource::IsPollNeeded()
{
  return m_nextRequestTime.load() <= std::chrono::steady_clock::now();
}

void HttpTraffSource::Poll()
{
  std::string data;
  std::set<MwmSet::MwmId> mwms;
  // retrieve MWMs before locking, as this locks the manager
  m_manager.GetActiveMwms(mwms);
  {
    std::lock_guard<std::mutex> lock(m_mutex);

    if (!m_subscriptionId.empty() && m_isSubscriptionOutdated && !mwms.empty())
    {
      ChangeSubscription(mwms);
      return;
    }

    if (!m_subscriptionId.empty())
      data = "<request operation=\"POLL\" subscription_id=\"" + m_subscriptionId + "\"/>";
  }

  if (data.empty())
  {
    // not subscribed (yet or any more), e.g. because a previous subscription attempt failed
    SubscribeToActiveMwms();
    return;
  }

  SendRequest(std::move(data), &HttpTraffSource::OnPollResponse);
}

void HttpTraffSource::OnPollResponse(TraffResponse & response)
{
  if (response.m_status == ResponseStatus::Ok
      || response.m_status == ResponseStatus::PartiallyCovered)
  {
    if (response.m_feed && !response.m_feed.value().empty())
      OnFeedReceived(response.m_feed.value());
    else
    {
      // an empty feed is a successful response, too: wait for the poll interval to elapse
      OnResponseOk();
      m_unknownSubscriptionCount = 0;
    }
  }
  else if (response.m_status == ResponseStatus::SubscriptionUnknown)
    OnSubscriptionUnknown();
  else
  {
    LOG(LWARNING, ("Poll returned", response.m_status));
    OnResponseFailed(response.m_status);
  }
}
}  // namespace traffxml
