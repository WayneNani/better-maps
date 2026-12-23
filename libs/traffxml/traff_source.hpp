#pragma once

#include "traffxml/traff_model.hpp"

#include "base/thread.hpp"

#include "indexer/mwm_set.hpp"

#include "platform/http_client.hpp"

#include "geometry/rect2d.hpp"

#include <chrono>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <vector>

namespace traffxml
{
class TraffSource;

/**
 * @brief Abstract class which manages TraFF sources.
 *
 * `TraffSource` and its subclasses register with `TraffSourceManager` upon creation. The
 * `TraffSourceManager` calls `TraffSource` methods to manage its subscription and poll for
 *  messages, and exposes a method to deliver message feeds.
 */
class TraffSourceManager
{
public:
  virtual ~TraffSourceManager() {}

  /**
   * @brief Retrieves all currently active MWMs.
   *
   * This method retrieves all MWMs for which traffic data is needed (viewport, current position
   * and route) and stores them in `activeMwms`.
   *
   * Implementations must ensure thread safety, so that this method can be called from any thread.
   *
   * @param activeMwms Retrieves the list of active MWMs.
   */
  virtual void GetActiveMwms(std::set<MwmSet::MwmId> & activeMwms) = 0;

  /**
   * @brief Processes a traffic feed.
   *
   * The feed may be a result of a pull operation, or received through a push operation.
   * (Push operations are not supported by all sources.)
   *
   * This method is safe to call from any thread.
   *
   * @param feed The traffic feed.
   */
  virtual void ReceiveFeed(traffxml::TraffFeed feed) = 0;

  /**
   * @brief Processes a traffic feed with all current messages of a service, i.e. drops earlier messages of the same
   * service which are missing in it.
   *
   * This method is safe to call from any thread.
   *
   * @param feed The traffic feed.
   * @param info The service, the area and the IDs of the messages in the feed.
   */
  virtual void ReceiveFullFeed(traffxml::TraffFeed feed, traffxml::FullFeedInfo info) = 0;

  /**
   * @brief Registers a `TraffSource`.
   * @param source The source.
   */
  virtual void RegisterSource(std::unique_ptr<TraffSource> source) = 0;
};

/**
 * @brief Abstract base class for TraFF sources.
 *
 * Subclasses encapsulate various forms of TraFF sources. The base class provides methods for
 * subscription management, message retrieval and service status.
 *
 * Any `TraffSource` method may call `TrafficManager` methods exposed through the
 * `TraffSourceManager` interface. The traffic manager must therefore ensure there is no conflict
 * between thread-synchronization mechanisms held when calling a `TraffSource` method and those
 * which may get requested when that method calls a `TraffSourceManager` method.
 *
 * Each subclass should implement a non-public constructor (private if the subclass is final,
 * protected otherwise) and a public factory method. The factory method takes the same arguments
 * as the constructor, creates an instance wrapped in a `std::unique_ptr` and registers it with
 * the `TraffSourceManager`. It can be implemented as follows:
 * ```
 * void SomeTraffSource::Create(TraffSourceManager & manager, SomeOtherArg & otherArg)
 * {
 *   std::unique_ptr<SomeTraffSource> source = std::unique_ptr<SomeTraffSource>(new SomeTraffSource(manager, otherArg));
 *   manager.RegisterSource(std::move(source));
 * }
 * ```
 *
 * Each subclass must provide implementations for `Subscribe()`, `ChangeSubscription()`,
 * `Unsubscribe()`, `IsPollNeeded()` and `Poll()`.
 *
 * Most of these methods can be called from any thread, including the UI thread (see documentation
 * of individual methods for details). This has two implications:
 *
 * Subclasses must ensure thread safety for methods they implement, in particular regarding access
 * to shared members. This can be done by locking `m_mutex`.
 *
 * Also, methods should not block or perform lengthy operations. Network operations must be
 * delegated to a separate thread (attempting a network operation on the UI thread will cause the
 * application to be killed on Android).
 *
 * This class provides various protected members which subclasses can build upon. These include a
 * reference to the `TraffSourceManager`, a mutex for thread-safe access, a subscription ID,
 * timestamps for the last request and response, as well as for the next request, a retry count
 * for failed operations, and an indication of a pending request.
 */
class TraffSource
{
public:
  /**
   * @brief Whether traffic data is available.
   *
   * The default value upon creating a new instance should be `Unknown`. After that, the value
   * should be changed based on the result of the last TraFF operation, as detailed below:
   *
   * `OK` changes the status from `Unknown`, or any error which would be resolved by the last
   * operation, to `IsAvailable`.
   *
   * `INVALID` indicates a condition which should be treated as a bug, either in the source or its
   * backend. It should generate a log entry, and changes the status to `Error`.
   *
   * `SUBSCRIPTION_REJECTED` changes the status to `SubscriptionRejected`.
   *
   * `NOT_COVERED` changes the status to `NotCovered`.
   *
   * `PARTIALLY_COVERED` has the same effect as `OK`.
   *
   * `SUBSCRIPTION_UNKNOWN` should be handled by clearing the subscription ID and resubscribing,
   * then setting the status based on the result of the new subscription.
   *
   * `INTERNAL_ERROR` changes the status to `Error`.
   *
   * If the source does not seem to be connected to a valid backend (e.g. if a HTTP source responds
   * with an HTTP error), the status should be changed to `Error`.
   *
   * If a TraFF `GET_CAPABILITIES` request returns a minimum version higher than supported by this
   * application, the status should be changed to `ExpiredApp` and no further requests to the source
   * should be attempted.
   *
   * @todo Should `PARTIALLY_COVERED`, or `GET_CAPABILITIES` reporting a target version higher than
   * supported, be stored in the class instance?
   */
  enum class Availability
  {
    /**
     * The source is working normally.
     * This status is reached after the first request was made, if it is successful.
     */
    IsAvailable,
    /**
     * The source, or its backend, rejected the subscription.
     * This may happen for various reasons, possibly because the requested area was too large.
     * An existing subscription ID (if any) remains valid, but no poll operations should be
     * attempted until the subscription is changed successfully.
     */
    SubscriptionRejected,
    /**
     * The requested area is not covered by the source.
     * An existing subscription ID (if any) remains valid, but poll operations will not return any
     * messages until the subscription is changed successfully.
     */
    NotCovered,
    /**
     * The source has reported an internal error, has reported an invalid request or returned
     * invalid data.
     * The failed operation should be retried at a resonably chosen interval. After the source
     * resumes normal operation, previously issued subscription IDs may no longer be valid (in which
     * case the caller should attempt to resubscribe) and/or messages may be repeated.
     */
    Error,
    /** The app does not support the minimum TraFF version required by the source. */
    ExpiredApp,
    /** No request was made yet. */
    Unknown
  };

  virtual ~TraffSource() {}

  /**
   * @brief Ensures we have a subscription covering the MWMs indicated.
   *
   * This method subscribes to a traffic service if not already subscribed, or changes the existing
   * subscription otherwise.
   *
   * The default implementation acquires the mutex before running the following code:
   *
   * ```
   * if (!IsSubscribed())
   *   Subscribe(mwms);
   * else
   *   ChangeSubscription(mwms);
   * ```
   *
   * Therefore, `IsSubscribed()`, `Subscribe()` and `ChangeSubscription()` need not (and should not)
   * acquire the mutex on their own.
   *
   * @param mwms The new set of MWMs for which data is needed.
   */
  virtual void SubscribeOrChangeSubscription(std::set<MwmSet::MwmId> & mwms);

  /**
   * @brief Whether this source should be polled.
   *
   * Prior to calling `Poll()` on a source, the caller should always first call `IsPollNeeded()` and
   * poll the source only if the result is true.
   *
   * It is up to the source to decide when to return true or false. Typically a source would return
   * false if another request is still pending, a predefined poll interval has not yet elapsed since
   * the previous successful response, during the retry interval following an error, or if an error
   * is not recoverable (such as `ExpiredApp`). In all other case it would return true.
   *
   * This method is only called from the `TrafficManager` worker thread.
   *
   * @return true if the source should be polled, false if not.
   */
  virtual bool IsPollNeeded() = 0;

  /**
   * @brief Polls the traffic service for updates.
   *
   * For sources which reliably push data, this implementation may do nothing.
   *
   * It is up to the caller to call `IsPollNeeded()` prior to calling this function, and use its
   * result to decide whether or not to poll, or to force a poll operation.
   *
   * Sources should handle cases in which the backend responds with `SUBSCRIPTION_UNKNOWN`, usually
   * by deleting the subscription ID and resubscribing to the set of active MWMs. The set of active
   * MWMs can be retrieved by calling `m_manager.GetActiveMwms()`.
   *
   * This method is only called from the `TrafficManager` worker thread.
   */
  virtual void Poll() = 0;

  /**
   * @brief Unsubscribes from a traffic service we are subscribed to.
   *
   * Unsubscribing without being subscribed is a no-op.
   */
  virtual void Unsubscribe() = 0;

protected:
  /**
   * @brief Constructs a new `TraffSource`.
   * @param manager The `TrafficSourceManager` instance to register the source with.
   */
  TraffSource(TraffSourceManager & manager);

  /**
   * @brief Returns a TraFF filter list for a set of MWMs.
   *
   * @param mwms The MWMs for which a filter list is to be created.
   * @return A `filter_list` in XML format.
   */
  static std::string GetMwmFilters(std::set<MwmSet::MwmId> & mwms);

  /**
   * @brief Returns the areas of a set of MWMs, i.e. those used by `GetMwmFilters()`.
   */
  static std::vector<m2::RectD> GetMwmRects(std::set<MwmSet::MwmId> const & mwms);

  /**
   * @brief Subscribes to a traffic service.
   *
   * If the default implementation of `SubscribeOrChangeSubscription()` is used, `m_mutex` is
   * acquired before this method is called, and implementations do not need to (and should not)
   * acquire it again. Any other calls to this method must be protected by acquiring `m_mutex`.
   *
   * @param mwms The MWMs for which data is needed.
   */
  virtual void Subscribe(std::set<MwmSet::MwmId> & mwms) = 0;

  /**
   * @brief Changes an existing traffic subscription.
   *
   * If the default implementation of `SubscribeOrChangeSubscription()` is used, `m_mutex` is
   * acquired before this method is called, and implementations do not need to (and should not)
   * acquire it again. Any other calls to this method must be protected by acquiring `m_mutex`.
   *
   * Sources should handle cases in which the backend responds with `SUBSCRIPTION_UNKNOWN`, usually
   * by deleting the subscription ID and resubscribing to `mwms`. Asynchronous implementations, in
   * which `mwms` may no longer be available when the operation completes, can retrieve the set of
   * active MWMs can be retrieved by calling `m_manager.GetActiveMwms()`.
   *
   * @param mwms The new set of MWMs for which data is needed.
   */
  virtual void ChangeSubscription(std::set<MwmSet::MwmId> & mwms) = 0;

  /**
   * @brief Whether we are currently subscribed to a traffic service.
   *
   * If the default implementation of `SubscribeOrChangeSubscription()` is used, `m_mutex` is
   * acquired before this method is called, and implementations do not need to (and should not)
   * acquire it again. Any other calls to this method must be protected by acquiring `m_mutex`.
   *
   * @return true if subscribed, false if not.
   */
  virtual bool IsSubscribed() { return !m_subscriptionId.empty(); }

  TraffSourceManager & m_manager;

  /**
   * @brief Mutex for access to shared members.
   *
   * Any access to members shared between threads must be protected by obtaining this mutex first.
   */
  std::mutex m_mutex;

  /**
   * @brief The subscription ID received from the backend.
   *
   * An empty subscription ID means no subscription.
   */
  std::string m_subscriptionId;

  /**
   * @brief When the last update request occurred.
   *
   * This timestamp is the basis for determining whether an update is needed.
   *
   * It is initially in the past. Subclasses that use it should update it whenever a request is made.
   */
  std::atomic<std::chrono::time_point<std::chrono::steady_clock>> m_lastRequestTime;

  /**
   * @brief When the last response was received.
   *
   * This timestamp is the basis for determining whether a network request timed out, or if data is
   * outdated.
   *
   * It is initially in the past. Subclasses that use it should update it whenever a response to a
   * request is received.
   */
  std::atomic<std::chrono::time_point<std::chrono::steady_clock>> m_lastResponseTime;

  /**
   * @brief When the next request should be made.
   *
   * This timestamp is initiated to current time and updated when a request is made, or a response
   * is received.
   *
   * It is initially in the present. Subclasses that use it should update it on every request or
   * response, setting it a defined timespan into the future.
   */
  std::atomic<std::chrono::time_point<std::chrono::steady_clock>> m_nextRequestTime = std::chrono::steady_clock::now();

  /**
   * @brief The number of failed traffic requests for this source.
   *
   * Reset when a request is successful.
   */
  std::atomic<int> m_retriesCount = 0;

  /**
   * @brief Whether a request is currently pending for this source.
   *
   * Set to `true` when a request is scheduled, reverted to `false` when a response is received or
   * the request fails.
   */
  std::atomic<bool> m_isWaitingForResponse = false;

  /**
   * @brief The last reported availability of the traffic source.
   *
   * See the documentation of `Availability` for possible values and their meanings.
   *
   * Availability is `Unknown` until a result for the first request (positive or negative) has been
   * received. Subclasses must update this value, ensuring it always correctly reflects the status
   * of the source.
   */
  std::atomic<Availability> m_lastAvailability = Availability::Unknown;

private:
  DISALLOW_COPY(TraffSource);
};

/**
 * @brief A mock TraFF source.
 *
 * This source will accept any and all subscription requests and return a static subscription ID.
 * Polling will return a static set of messages.
 */
class MockTraffSource : public TraffSource
{
public:
  /**
   * @brief Creates a new `MockTraffSource` instance and registers it with the traffic manager.
   *
   * @param manager The traffic manager to register the new instance with
   */
  static void Create(TraffSourceManager & manager);

  /**
   * @brief Subscribes to a traffic service.
   *
   * @param mwms The MWMs for which data is needed.
   */
  virtual void Subscribe(std::set<MwmSet::MwmId> & mwms) override;

  /**
   * @brief Changes an existing traffic subscription.
   *
   * @param mwms The new set of MWMs for which data is needed.
   */
  virtual void ChangeSubscription(std::set<MwmSet::MwmId> & mwms) override;

  /**
   * @brief Unsubscribes from a traffic service we are subscribed to.
   */
  virtual void Unsubscribe() override;

  /**
   * @brief Whether this source should be polled.
   *
   * Prior to calling `Poll()` on a source, the caller should always first call `IsPollNeeded()` and
   * poll the source only if the result is true.
   *
   * This implementation uses `m_nextRequestTime` to determine when the next poll is due. When a
   * feed is received, `m_nextRequestTime` is set to a point in time 5 minutes in the future. As
   * long as `m_nextRequestTime` is in the future, this method returns false.
   *
   * @return true if the source should be polled, false if not.
   */
  virtual bool IsPollNeeded() override;

  /**
   * @brief Polls the traffic service for updates.
   */
  virtual void Poll() override;

protected:
  /**
   * @brief Constructs a new `MockTraffSource`.
   * @param manager The `TrafficSourceManager` instance to register the source with.
   */
  MockTraffSource(TraffSourceManager & manager);

private:
  /**
   * @brief The update interval, 5 minutes.
   */
  static auto constexpr m_updateInterval = std::chrono::minutes(5);
};

/**
 * @brief Prepares a HTTP request to a TraFF service: the request as XML body (POST) and, if `token`
 * is not empty, the header `Authorization: Bearer <token>` (better-maps: device token of
 * services/traff-server).
 *
 * @param request The request to prepare.
 * @param token The access token, empty for none. It is never logged.
 * @param data The TraFF request, in XML format.
 */
void PrepareHttpRequest(platform::HttpClient & request, std::string const & token, std::string data);

/**
 * @brief A TraFF source backed by a HTTP[S] server.
 */
class HttpTraffSource : public TraffSource
{
public:
  /**
   * @brief Creates a new `HttpTraffSource` instance and registers it with the traffic manager.
   *
   * @param manager The traffic manager to register the new instance with
   * @param url The URL for the TraFF service API.
   * @param token The access token sent as `Authorization: Bearer` with every request, empty for none.
   */
  static void Create(TraffSourceManager & manager, std::string const & url, std::string const & token = {});

  /**
   * @brief Prepares the HTTP traffic source for unloading.
   *
   * If there is still an active subscription, it unsubscribes, but without processing the result
   * received from the service. Responses to requests which are still in flight are ignored, i.e. no
   * messages from this source reach the manager after this method has returned.
   */
  // TODO move this to the parent class and override it here?
  void Close();

  ~HttpTraffSource() override;

  /**
   * @brief Subscribes to a traffic service.
   *
   * @param mwms The MWMs for which data is needed.
   */
  virtual void Subscribe(std::set<MwmSet::MwmId> & mwms) override;

  /**
   * @brief Changes an existing traffic subscription.
   *
   * @param mwms The new set of MWMs for which data is needed.
   */
  virtual void ChangeSubscription(std::set<MwmSet::MwmId> & mwms) override;

  /**
   * @brief Unsubscribes from a traffic service we are subscribed to.
   */
  virtual void Unsubscribe() override;

  /**
   * @brief Whether this source should be polled.
   *
   * Prior to calling `Poll()` on a source, the caller should always first call `IsPollNeeded()` and
   * poll the source only if the result is true.
   *
   * This implementation uses `m_nextRequestTime` to determine when the next poll is due. Whenever
   * the service responds successfully (with or without messages), `m_nextRequestTime` is set to
   * `GetPollInterval()` in the future. After a failed request, it is set to `GetRetryInterval()` in the
   * future, so that the attempt is repeated by a later poll. As long as `m_nextRequestTime` is in the
   * future, or while waiting for a response, this method returns false.
   *
   * @return true if the source should be polled, false if not.
   */
  virtual bool IsPollNeeded() override;

  /**
   * @brief Polls the traffic service for updates.
   *
   * If there is no subscription (e.g. because the initial subscription attempt failed, or the
   * service no longer recognized the subscription), this method subscribes to the currently active
   * MWMs instead.
   */
  virtual void Poll() override;

  /**
   * @brief Returns the interval between two poll operations.
   *
   * This is the default update interval (5 minutes). If the service has indicated a subscription
   * timeout, the interval is limited to half that timeout, ensuring the subscription is kept alive.
   */
  std::chrono::steady_clock::duration GetPollInterval() const;

  /**
   * @brief Returns the time to wait after a failed request.
   *
   * It starts at 30 seconds and doubles with every failure in a row, up to the default update interval.
   */
  std::chrono::steady_clock::duration GetRetryInterval() const;

protected:
  /**
   * @brief Constructs a new `HttpTraffSource`.
   * @param manager The `TrafficSourceManager` instance to register the source with.
   * @param url The URL for the TraFF service API.
   * @param token The access token sent as `Authorization: Bearer` with every request, empty for none.
   */
  HttpTraffSource(TraffSourceManager & manager, std::string const & url, std::string const & token = {});

  /// Sends a TraFF request (in XML format) to a service and returns the response, see `GetPostFn()`.
  using PostFn = std::function<TraffResponse(std::string const & data)>;

  /**
   * @brief Returns a function which sends a TraFF request to the service and returns the response.
   *
   * The function blocks until a response has been received or the request has failed; network or HTTP
   * errors are reported as `ResponseStatus::InternalError`. It is only called from within tasks passed
   * to `RunAsync()`, possibly after this source has been destroyed. Therefore, it must not access the
   * source. Tests may override this method to simulate a service.
   */
  virtual PostFn GetPostFn() const;

  /**
   * @brief Runs a task asynchronously.
   *
   * The default implementation runs the task on a new, detached thread. Tests may override it to
   * control when tasks are run. The task does not depend on the lifetime of this source.
   *
   * @param task The task to run.
   */
  virtual void RunAsync(std::function<void()> && task);

private:
  /**
   * @brief Connects tasks waiting for a response to the source, which may be gone by then.
   *
   * Tasks share ownership of the link and hold `m_mutex` while they access the source. This means that
   * `Close()` and the destructor wait until a response which is being processed is done with the source
   * (but not for responses which have not been received yet, these are dropped).
   *
   * The mutex of the link is always locked before `TraffSource::m_mutex` and the mutex of the manager.
   */
  struct Link
  {
    std::mutex m_mutex;
    HttpTraffSource * m_source = nullptr;
  };

  using ResponseHandler = void (HttpTraffSource::*)(TraffResponse & response);

  /**
   * @brief Sends a request asynchronously and passes the response to `handler`, unless this source has
   * been closed or destroyed by then.
   *
   * If a subscription is established after the source has been closed, it is cancelled right away.
   *
   * @param data The TraFF request, in XML format.
   * @param handler The method which processes the response.
   * @param area Passed on to the handler as `TraffResponse::m_requestedArea`.
   */
  void SendRequest(std::string && data, ResponseHandler handler, std::vector<m2::RectD> && area = {});

  /**
   * @brief Ensures that no response reaches this source any more.
   */
  void Unlink();

  /**
   * @brief Subscribes to the currently active MWMs, unless subscribed already.
   *
   * The set of active MWMs is retrieved from the traffic source manager. If it is empty, or if a
   * subscribe request is already pending, this method is a no-op.
   *
   * The caller must not hold `m_mutex`.
   */
  void SubscribeToActiveMwms();

  /**
   * @brief Handles a `SUBSCRIPTION_UNKNOWN` response.
   *
   * Clears the subscription ID and subscribes again to the currently active MWMs.
   *
   * The caller must not hold `m_mutex`.
   */
  void OnSubscriptionUnknown();

  /**
   * @brief Updates the timestamps and availability after a successful response.
   */
  void OnResponseOk();

  /**
   * @brief Updates timestamps and availability after an unsuccessful response.
   * @param status The status reported in the response.
   */
  void OnResponseFailed(ResponseStatus status);

  /**
   * @brief Processes a TraFF feed.
   * @param feed The feed.
   * @param fullFeedArea The area for which the feed has all messages, empty if it may have just some of them.
   */
  void OnFeedReceived(TraffFeed & feed, std::vector<m2::RectD> const & fullFeedArea = {});

  /**
   * @brief Processes the response to a subscribe request.
   * @param response The response to the subscribe operation.
   */
  void OnSubscribeResponse(TraffResponse & response);

  /**
   * @brief Processes the response to a change subscription request.
   * @param response The response to the change subscription operation.
   */
  void OnChangeSubscriptionResponse(TraffResponse & response);

  /**
   * @brief Processes the response to an unsubscribe request.
   * @param response The response to the unsubscribe operation.
   */
  void OnUnsubscribeResponse(TraffResponse & response);

  /**
   * @brief Processes the response to a poll request.
   * @param response The response to the poll operation.
   */
  void OnPollResponse(TraffResponse & response);

  /**
   * @brief The update interval, 5 minutes.
   */
  static auto constexpr m_updateInterval = std::chrono::minutes(5);

  /**
   * @brief The URL for the TraFF service.
   */
  const std::string m_url;

  /**
   * @brief Identifies the service in `TraffMessage::m_origin`. A hash, as the URL should not appear in more files.
   */
  const std::string m_origin;

  /**
   * @brief The access token for the TraFF service, empty for none. Never logged.
   */
  const std::string m_token;

  /**
   * @brief The subscription timeout reported by the service, in seconds; 0 if unknown.
   */
  std::atomic<uint32_t> m_timeout = 0;

  /**
   * @brief Whether a subscribe request has been sent and no response has been processed yet.
   *
   * Access must be protected by `m_mutex`.
   */
  bool m_isSubscribePending = false;

  /**
   * @brief Whether the last request to change the subscription failed, i.e. the service still uses the
   * previous set of MWMs. The next poll will repeat it.
   *
   * Access must be protected by `m_mutex`.
   */
  bool m_isSubscriptionOutdated = false;

  /**
   * @brief How many times in a row the service did not recognize the subscription, without delivering
   * any data in between.
   */
  std::atomic<int> m_unknownSubscriptionCount = 0;

  std::shared_ptr<Link> const m_link = std::make_shared<Link>();
};
}  // namespace traffxml
