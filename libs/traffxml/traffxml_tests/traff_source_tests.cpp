#include "testing/testing.hpp"

#include "traffxml/traffxml_tests/traff_test_support.hpp"

#include "traffxml/traff_model_xml.hpp"
#include "traffxml/traff_source.hpp"

#include "indexer/data_source.hpp"

#include "platform/http_client.hpp"
#include "platform/local_country_file.hpp"

#include <chrono>
#include <condition_variable>
#include <functional>
#include <memory>
#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <thread>
#include <unordered_set>
#include <utility>
#include <vector>

namespace traff_source_tests
{
using namespace std::chrono;
using traffxml::TraffSource;
using traffxml_tests::MakeMessageXml;
using traffxml_tests::MakeResponseXml;
using traffxml_tests::ScriptedHttpTraffSource;
using traffxml_tests::TestSourceManager;

// Tolerance for comparing points in time computed by the source with points in time computed here.
auto constexpr kTolerance = seconds(5);

std::string const kCongestion = R"(<event class="CONGESTION" type="CONGESTION_STATIONARY_TRAFFIC"/>)";

class HttpTraffSourceTest
{
public:
  HttpTraffSourceTest()
  {
    auto const result = m_dataSource.RegisterMap(platform::LocalCountryFile::MakeForTesting("minsk-pass"));
    TEST_EQUAL(result.second, MwmSet::RegResult::Success, ());
    m_mwmId = result.first;
    m_mwms = {m_mwmId};
    m_manager.SetActiveMwms(m_mwms);
  }

  /// Subscribes and returns once the subscription with ID `subscriptionId` is established.
  void Subscribe(std::string const & subscriptionId, std::string const & timeoutAttr = R"(timeout="3600")")
  {
    m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id=")" + subscriptionId + R"(" )" + timeoutAttr,
                                           MakeMessageXml("test:" + subscriptionId, kCongestion)));
    m_source.SubscribeOrChangeSubscription(m_mwms);
    m_source.RunPendingTasks();
    TEST_EQUAL(m_source.GetSubscriptionId(), subscriptionId, ());
  }

  static bool IsAbout(steady_clock::time_point actual, steady_clock::time_point expected)
  {
    return actual >= expected - kTolerance && actual <= expected + kTolerance;
  }

protected:
  FrozenDataSource m_dataSource;
  MwmSet::MwmId m_mwmId;
  std::set<MwmSet::MwmId> m_mwms;
  TestSourceManager m_manager;
  ScriptedHttpTraffSource m_source{m_manager};
};

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_SubscribeDeliversFeed)
{
  Subscribe("sub1");

  auto const & requests = m_source.GetRequests();
  TEST_EQUAL(requests.size(), 1, ());
  TEST_EQUAL(m_source.GetOperation(0), "SUBSCRIBE", ());
  // filter list generated from the active MWM
  TEST(requests[0].find("<filter bbox=\"") != std::string::npos, (requests[0]));

  auto const feeds = m_manager.GetFeeds();
  TEST_EQUAL(feeds.size(), 1, ());
  TEST_EQUAL(feeds[0].size(), 1, ());
  TEST_EQUAL(feeds[0][0].m_id, "test:sub1", ());
  TEST(m_source.GetAvailability() == TraffSource::Availability::IsAvailable, ());
  TEST(!m_source.IsPollNeeded(), ());
  TEST(IsAbout(m_source.GetNextRequestTime(), steady_clock::now() + minutes(5)), ());
}

// Only the answer to a new subscription has all messages, and only if the service covers the whole area.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_FullFeed)
{
  Subscribe("sub1");
  auto fullFeeds = m_manager.GetFullFeeds();
  TEST_EQUAL(fullFeeds.size(), 1, ());
  TEST(!fullFeeds[0].m_origin.empty(), ());
  TEST(fullFeeds[0].m_messageIds == std::unordered_set<std::string>({"test:sub1"}), ());
  TEST_EQUAL(fullFeeds[0].m_area, std::vector<m2::RectD>({m_mwmId.GetInfo()->m_bordersRect}), ());
  TEST_EQUAL(m_manager.GetFeeds()[0][0].m_origin, fullFeeds[0].m_origin, ());

  auto const feed = MakeMessageXml("test:1", kCongestion);
  m_source.QueueResponse(MakeResponseXml("OK", "", feed));
  m_source.Poll();
  m_source.RunPendingTasks();
  m_source.QueueResponse(MakeResponseXml("OK", "", feed));
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetOperation(2), "SUBSCRIPTION_CHANGE", ());
  TEST_EQUAL(m_manager.GetFeeds().size(), 3, ());
  TEST_EQUAL(m_manager.GetFeeds()[1][0].m_origin, fullFeeds[0].m_origin, ());
  TEST_EQUAL(m_manager.GetFullFeeds().size(), 1, ());

  // A new subscription, but the service does not cover all of the area.
  m_source.QueueResponse(MakeResponseXml("OK"));
  m_source.Unsubscribe();
  m_source.QueueResponse(MakeResponseXml("PARTIALLY_COVERED", R"(subscription_id="sub2")", feed));
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();
  TEST_EQUAL(m_manager.GetFeeds().size(), 4, ());
  TEST_EQUAL(m_manager.GetFullFeeds().size(), 1, ());
}

// On startup, the traffic manager is enabled before the viewport (and the access token) is known.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_NoRequestWithoutActiveMwms)
{
  std::set<MwmSet::MwmId> none;
  m_source.SubscribeOrChangeSubscription(none);
  m_source.RunPendingTasks();
  TEST(m_source.GetRequests().empty(), (m_source.GetRequests()));

  // As soon as there are maps, the subscription is made.
  Subscribe("sub1");
  TEST_EQUAL(m_source.GetRequests().size(), 1, ());

  // An empty filter list would ask for everything: keep the subscription as it is.
  m_source.SubscribeOrChangeSubscription(none);
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetRequests().size(), 1, ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub1", ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_SubscribeWithoutFeedPollsImmediately)
{
  m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub1" timeout="3600")"));
  m_source.QueueResponse(MakeResponseXml("OK", "", MakeMessageXml("test:1", kCongestion)));
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetRequests().size(), 2, ());
  TEST_EQUAL(m_source.GetOperation(1), "POLL", ());
  TEST_EQUAL(m_source.GetRequestSubscriptionId(1), "sub1", ());
  TEST_EQUAL(m_manager.GetFeeds().size(), 1, ());
}

// Bug fix: an empty feed is a successful response and must not cause polling at every opportunity.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_EmptyPollFeedSetsNextRequestTime)
{
  Subscribe("sub1");

  // `<feed/>` and a response without a feed element are both empty
  for (auto const & response : {MakeResponseXml("OK", "", std::string()), MakeResponseXml("OK")})
  {
    m_source.ExpireNextRequestTime();
    TEST(m_source.IsPollNeeded(), ());

    m_source.QueueResponse(response);
    m_source.Poll();
    m_source.RunPendingTasks();

    TEST(!m_source.IsPollNeeded(), (response));
    TEST(IsAbout(m_source.GetNextRequestTime(), steady_clock::now() + minutes(5)), (response));
    TEST(m_source.GetAvailability() == TraffSource::Availability::IsAvailable, ());
  }
  // only the subscribe response carried messages
  TEST_EQUAL(m_manager.GetFeeds().size(), 1, ());
  TEST_EQUAL(m_source.GetRequests().size(), 3, ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_PollFeedIsDelivered)
{
  Subscribe("sub1");
  m_source.ExpireNextRequestTime();
  m_source.QueueResponse(MakeResponseXml("OK", "", MakeMessageXml("test:2", kCongestion)));
  m_source.Poll();
  m_source.RunPendingTasks();

  auto const feeds = m_manager.GetFeeds();
  TEST_EQUAL(feeds.size(), 2, ());
  TEST_EQUAL(feeds[1][0].m_id, "test:2", ());
  TEST(!m_source.IsPollNeeded(), ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_PollPartiallyCoveredIsSuccess)
{
  Subscribe("sub1");
  m_source.ExpireNextRequestTime();
  m_source.QueueResponse(MakeResponseXml("PARTIALLY_COVERED", "", MakeMessageXml("test:2", kCongestion)));
  m_source.Poll();
  m_source.RunPendingTasks();

  TEST_EQUAL(m_manager.GetFeeds().size(), 2, ());
  TEST(m_source.GetAvailability() == TraffSource::Availability::IsAvailable, ());
  TEST(!m_source.IsPollNeeded(), ());
}

// The poll interval is limited by the subscription timeout reported by the service.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_TimeoutLimitsPollInterval)
{
  struct Case
  {
    std::string m_timeoutAttr;
    steady_clock::duration m_expected;
  };
  Case const cases[] = {
      {"", minutes(5)},                     // no timeout: default interval
      {R"(timeout="0")", minutes(5)},       // 0 means no timeout
      {R"(timeout="3600")", minutes(5)},    // long timeout: default interval
      {R"(timeout="600")", minutes(5)},     // half the timeout equals the default interval
      {R"(timeout="120")", seconds(60)},    // short timeout: poll at half the timeout
  };

  for (auto const & c : cases)
  {
    TestSourceManager manager;
    manager.SetActiveMwms(m_mwms);
    ScriptedHttpTraffSource source(manager);
    source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub" )" + c.m_timeoutAttr,
                                         MakeMessageXml("test:1", kCongestion)));
    source.SubscribeOrChangeSubscription(m_mwms);
    source.RunPendingTasks();

    TEST_EQUAL(source.GetPollInterval(), c.m_expected, (c.m_timeoutAttr));
    TEST(IsAbout(source.GetNextRequestTime(), steady_clock::now() + c.m_expected), (c.m_timeoutAttr));

    // the interval also applies after polls with empty feeds
    source.ExpireNextRequestTime();
    source.QueueResponse(MakeResponseXml("OK"));
    source.Poll();
    source.RunPendingTasks();
    TEST(IsAbout(source.GetNextRequestTime(), steady_clock::now() + c.m_expected), (c.m_timeoutAttr));
  }
}

// Bug fix: after SUBSCRIPTION_UNKNOWN (e.g. service restarted), the source subscribes again.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ResubscribeAfterPollSubscriptionUnknown)
{
  Subscribe("sub1");

  m_source.ExpireNextRequestTime();
  m_source.QueueResponse(MakeResponseXml("SUBSCRIPTION_UNKNOWN"));
  m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub2" timeout="3600")",
                                         MakeMessageXml("test:after-restart", kCongestion)));
  m_source.Poll();
  m_source.RunPendingTasks();

  auto const & requests = m_source.GetRequests();
  TEST_EQUAL(requests.size(), 3, ());
  TEST_EQUAL(m_source.GetOperation(1), "POLL", ());
  TEST_EQUAL(m_source.GetRequestSubscriptionId(1), "sub1", ());
  TEST_EQUAL(m_source.GetOperation(2), "SUBSCRIBE", ());
  TEST(requests[2].find("<filter bbox=\"") != std::string::npos, (requests[2]));
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub2", ());

  auto const feeds = m_manager.GetFeeds();
  TEST_EQUAL(feeds.size(), 2, ());
  TEST_EQUAL(feeds[1][0].m_id, "test:after-restart", ());
  TEST(!m_source.IsPollNeeded(), ());

  // subsequent polls use the new subscription
  m_source.ExpireNextRequestTime();
  m_source.QueueResponse(MakeResponseXml("OK"));
  m_source.Poll();
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetOperation(3), "POLL", ());
  TEST_EQUAL(m_source.GetRequestSubscriptionId(3), "sub2", ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ResubscribeAfterChangeSubscriptionUnknown)
{
  Subscribe("sub1");

  m_source.QueueResponse(MakeResponseXml("SUBSCRIPTION_UNKNOWN"));
  m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub2")",
                                         MakeMessageXml("test:after-restart", kCongestion)));
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetRequests().size(), 3, ());
  TEST_EQUAL(m_source.GetOperation(1), "SUBSCRIPTION_CHANGE", ());
  TEST_EQUAL(m_source.GetRequestSubscriptionId(1), "sub1", ());
  TEST_EQUAL(m_source.GetOperation(2), "SUBSCRIBE", ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub2", ());
  TEST_EQUAL(m_manager.GetFeeds().size(), 2, ());
}

// Without active MWMs there is nothing to subscribe to; the next poll subscribes once there are.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ResubscribeWaitsForActiveMwms)
{
  Subscribe("sub1");

  m_manager.SetActiveMwms({});
  m_source.ExpireNextRequestTime();
  m_source.QueueResponse(MakeResponseXml("SUBSCRIPTION_UNKNOWN"));
  m_source.Poll();
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetRequests().size(), 2, ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "", ());

  // still no active MWMs: polling does not send anything
  m_source.Poll();
  TEST_EQUAL(m_source.RunPendingTasks(), 0, ());
  TEST_EQUAL(m_source.GetRequests().size(), 2, ());

  m_manager.SetActiveMwms(m_mwms);
  m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub2")", MakeMessageXml("test:2", kCongestion)));
  m_source.Poll();
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetRequests().size(), 3, ());
  TEST_EQUAL(m_source.GetOperation(2), "SUBSCRIBE", ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub2", ());
}

// A failed subscription attempt (e.g. service unreachable) is repeated by a later poll.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_RetrySubscribeAfterTransportError)
{
  m_source.QueueTransportError();
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetSubscriptionId(), "", ());
  TEST(m_source.GetAvailability() == TraffSource::Availability::Error, ());
  // do not retry immediately
  TEST(!m_source.IsPollNeeded(), ());
  TEST(IsAbout(m_source.GetNextRequestTime(), steady_clock::now() + seconds(30)), ());

  m_source.ExpireNextRequestTime();
  TEST(m_source.IsPollNeeded(), ());
  m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub1")", MakeMessageXml("test:1", kCongestion)));
  m_source.Poll();
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetRequests().size(), 2, ());
  TEST_EQUAL(m_source.GetOperation(1), "SUBSCRIBE", ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub1", ());
  TEST(m_source.GetAvailability() == TraffSource::Availability::IsAvailable, ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_NoSecondSubscribeWhilePending)
{
  m_source.SubscribeOrChangeSubscription(m_mwms);
  TEST_EQUAL(m_source.GetPendingTaskCount(), 1, ());

  // a poll while the subscribe request is in flight must not subscribe a second time
  m_source.Poll();
  TEST_EQUAL(m_source.GetPendingTaskCount(), 1, ());

  m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub1")", MakeMessageXml("test:1", kCongestion)));
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetRequests().size(), 1, ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub1", ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_SubscribeNotCovered)
{
  m_source.QueueResponse(MakeResponseXml("NOT_COVERED"));
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetSubscriptionId(), "", ());
  TEST(m_source.GetAvailability() == TraffSource::Availability::NotCovered, ());
  TEST(!m_source.IsPollNeeded(), ());
  TEST(m_manager.GetFeeds().empty(), ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_PollErrorIsRetried)
{
  Subscribe("sub1");
  m_source.ExpireNextRequestTime();
  m_source.QueueResponse(MakeResponseXml("INTERNAL_ERROR"));
  m_source.Poll();
  m_source.RunPendingTasks();

  TEST(m_source.GetAvailability() == TraffSource::Availability::Error, ());
  // subscription is kept, poll is retried, but not immediately
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub1", ());
  TEST(!m_source.IsPollNeeded(), ());
}

// The service may be down or overloaded: wait longer after each failure, until there is a successful response.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_RetryIntervalGrows)
{
  Subscribe("sub1");
  for (auto const expected : {seconds(30), seconds(60), seconds(120), seconds(240), seconds(300), seconds(300)})
  {
    m_source.ExpireNextRequestTime();
    m_source.QueueTransportError();
    m_source.Poll();
    m_source.RunPendingTasks();
    TEST(IsAbout(m_source.GetNextRequestTime(), steady_clock::now() + expected), (expected.count()));
  }

  m_source.QueueResponse(MakeResponseXml("OK"));
  m_source.Poll();
  m_source.RunPendingTasks();
  TEST(IsAbout(m_source.GetNextRequestTime(), steady_clock::now() + minutes(5)), ());

  m_source.QueueTransportError();
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();
  TEST(IsAbout(m_source.GetNextRequestTime(), steady_clock::now() + seconds(30)), ());
}

// The manager checks more often than a slow service responds.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_NoSecondPollWhilePending)
{
  Subscribe("sub1");
  m_source.ExpireNextRequestTime();
  m_source.Poll();
  TEST(!m_source.IsPollNeeded(), ());
}

// If the change does not get through, the service keeps sending messages for the previous region.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_FailedChangeIsRepeated)
{
  Subscribe("sub1");
  m_source.QueueTransportError();
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();
  TEST(!m_source.IsPollNeeded(), ());

  m_source.QueueResponse(MakeResponseXml("OK", "", MakeMessageXml("test:changed", kCongestion)));
  m_source.Poll();
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetOperation(2), "SUBSCRIPTION_CHANGE", ());

  m_source.QueueResponse(MakeResponseXml("OK"));
  m_source.Poll();
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetOperation(3), "POLL", ());
}

// A service which hands out subscriptions but does not know them must not be asked in a loop.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_UnknownSubscriptionDoesNotLoop)
{
  for (int i = 0; i < 10; ++i)
  {
    // no feed in the response, the source polls right away
    m_source.QueueResponse(MakeResponseXml("OK", R"(subscription_id="sub1")"));
    m_source.QueueResponse(MakeResponseXml("SUBSCRIPTION_UNKNOWN"));
  }
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();
  TEST_EQUAL(m_source.GetRequests().size(), 4, ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "", ());
  TEST(!m_source.IsPollNeeded(), ());
}

// Changing the server or its token replaces the source while requests are in flight.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ResponseAfterDestruction)
{
  auto source = std::make_unique<ScriptedHttpTraffSource>(m_manager);
  auto const service = source->GetService();
  source->QueueResponse(MakeResponseXml("OK", R"(subscription_id="old")", MakeMessageXml("test:1", kCongestion)));
  source->SubscribeOrChangeSubscription(m_mwms);
  source->RunPendingTasks();
  TEST_EQUAL(m_manager.GetFeeds().size(), 1, ());

  source->QueueResponse(MakeResponseXml("OK", "", MakeMessageXml("test:late", kCongestion)));
  source->Poll();
  source->SubscribeOrChangeSubscription(m_mwms);
  source->QueueResponse(MakeResponseXml("SUBSCRIPTION_UNKNOWN"));
  source->Close();
  source->QueueResponse(MakeResponseXml("OK"));
  source.reset();

  TEST_EQUAL(service->RunPendingTasks(), 3, ());
  // the messages of the old server do not reach the manager, and there is no new subscription
  TEST_EQUAL(m_manager.GetFeeds().size(), 1, ());
  TEST_EQUAL(service->m_requests.size(), 4, ());
  TEST_EQUAL(traffxml_tests::GetRootAttribute(service->m_requests.back(), "operation"), "UNSUBSCRIBE", ());
}

// Nobody else would cancel a subscription which is established after the source was closed.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_LateSubscriptionIsCancelled)
{
  auto source = std::make_unique<ScriptedHttpTraffSource>(m_manager);
  auto const service = source->GetService();
  source->QueueResponse(MakeResponseXml("OK", R"(subscription_id="late")", MakeMessageXml("test:late", kCongestion)));
  source->QueueResponse(MakeResponseXml("OK"));
  source->SubscribeOrChangeSubscription(m_mwms);
  source->Close();
  source.reset();

  TEST_EQUAL(service->RunPendingTasks(), 1, ());
  TEST(m_manager.GetFeeds().empty(), ());
  TEST_EQUAL(service->m_requests.size(), 2, ());
  TEST_EQUAL(traffxml_tests::GetRootAttribute(service->m_requests[1], "operation"), "UNSUBSCRIBE", ());
  TEST_EQUAL(traffxml_tests::GetRootAttribute(service->m_requests[1], "subscription_id"), "late", ());
}

// An exception must neither leave the thread nor block the source forever.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ExceptionInRequest)
{
  class ThrowingSource : public ScriptedHttpTraffSource
  {
  public:
    using ScriptedHttpTraffSource::ScriptedHttpTraffSource;

  protected:
    PostFn GetPostFn() const override
    {
      return [](std::string const &) -> traffxml::TraffResponse { throw std::out_of_range("stoi"); };
    }
  };

  ThrowingSource source(m_manager);
  for (int i = 0; i < 2; ++i)
  {
    source.SubscribeOrChangeSubscription(m_mwms);
    TEST_EQUAL(source.RunPendingTasks(), 1, ());
    TEST(source.GetAvailability() == TraffSource::Availability::Error, ());
    TEST(!source.IsPollNeeded(), ());
  }
}

// Real threads: sources are replaced while their requests are answered. Run with a sanitizer to be sure.
UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ReplaceWhileRequestsAreInFlight)
{
  struct Counter
  {
    std::mutex m_mutex;
    std::condition_variable m_condition;
    int m_running = 0;
  };

  class ThreadedSource : public traffxml::HttpTraffSource
  {
  public:
    ThreadedSource(traffxml::TraffSourceManager & manager, std::shared_ptr<Counter> counter)
      : HttpTraffSource(manager, "http://traff.invalid/")
      , m_counter(std::move(counter))
    {}

  protected:
    PostFn GetPostFn() const override
    {
      return [](std::string const & data)
      {
        std::this_thread::sleep_for(microseconds(200));
        if (traffxml_tests::GetRootAttribute(data, "operation") == "SUBSCRIBE")
          return traffxml::ParseResponse(MakeResponseXml("OK", R"(subscription_id="1" timeout="60")"));
        return traffxml::ParseResponse(MakeResponseXml("OK", "", MakeMessageXml("test", kCongestion)));
      };
    }

    void RunAsync(std::function<void()> && task) override
    {
      {
        std::lock_guard<std::mutex> lock(m_counter->m_mutex);
        ++m_counter->m_running;
      }
      std::thread([counter = m_counter, task = std::move(task)]
      {
        task();
        std::lock_guard<std::mutex> lock(counter->m_mutex);
        --counter->m_running;
        counter->m_condition.notify_all();
      }).detach();
    }

  private:
    std::shared_ptr<Counter> const m_counter;
  };

  auto const counter = std::make_shared<Counter>();
  for (int i = 0; i < 300; ++i)
  {
    auto source = std::make_unique<ThreadedSource>(m_manager, counter);
    source->SubscribeOrChangeSubscription(m_mwms);
    std::this_thread::sleep_for(microseconds(i % 10 * 100));
    source->Poll();
    source->Close();
    auto const feeds = m_manager.GetFeeds().size();
    source.reset();
    TEST_EQUAL(m_manager.GetFeeds().size(), feeds, ());
  }

  std::unique_lock<std::mutex> lock(counter->m_mutex);
  TEST(counter->m_condition.wait_for(lock, seconds(30), [&counter] { return counter->m_running == 0; }), ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_ChangeSubscription)
{
  Subscribe("sub1");
  m_source.QueueResponse(MakeResponseXml("OK", "", MakeMessageXml("test:changed", kCongestion)));
  m_source.SubscribeOrChangeSubscription(m_mwms);
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetOperation(1), "SUBSCRIPTION_CHANGE", ());
  TEST_EQUAL(m_source.GetRequestSubscriptionId(1), "sub1", ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "sub1", ());
  TEST_EQUAL(m_manager.GetFeeds().size(), 2, ());
}

UNIT_CLASS_TEST(HttpTraffSourceTest, HttpTraffSource_Unsubscribe)
{
  Subscribe("sub1");
  m_source.QueueResponse(MakeResponseXml("OK"));
  m_source.Unsubscribe();
  m_source.RunPendingTasks();

  TEST_EQUAL(m_source.GetOperation(1), "UNSUBSCRIBE", ());
  TEST_EQUAL(m_source.GetRequestSubscriptionId(1), "sub1", ());
  TEST_EQUAL(m_source.GetSubscriptionId(), "", ());

  // unsubscribing again is a no-op
  m_source.Unsubscribe();
  TEST_EQUAL(m_source.RunPendingTasks(), 0, ());
}
// better-maps: every request carries the device token of services/traff-server, if one is set.
UNIT_TEST(HttpTraffSource_RequestCarriesBearerToken)
{
  std::string const request = R"(<request operation="GET_CAPABILITIES"/>)";
  platform::HttpClient withToken("https://traff.example.org/");
  traffxml::PrepareHttpRequest(withToken, "tok-0123456789abcdefghij", request);
  auto const & headers = withToken.GetHeaders();
  auto const auth = headers.find("Authorization");
  TEST(auth != headers.end(), ());
  TEST_EQUAL(auth->second, "Bearer tok-0123456789abcdefghij", ());
  auto const type = headers.find("Content-Type");
  TEST(type != headers.end(), ());
  TEST_EQUAL(type->second, "application/xml", ());
  TEST_EQUAL(withToken.HttpMethod(), "POST", ());

  // No token: no Authorization header at all (e.g. a public TraFF service).
  platform::HttpClient withoutToken("https://traff.example.org/");
  traffxml::PrepareHttpRequest(withoutToken, "", request);
  TEST(withoutToken.GetHeaders().find("Authorization") == withoutToken.GetHeaders().end(), ());
  TEST_EQUAL(withoutToken.HttpMethod(), "POST", ());

  // The token is not part of what DebugPrint() would log.
  TEST(DebugPrint(withToken).find("tok-0123456789abcdefghij") == std::string::npos, ());
}
}  // namespace traff_source_tests
