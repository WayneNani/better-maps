#include "testing/testing.hpp"

#include "traffxml/traff_model.hpp"

#include "geometry/mercator.hpp"
#include "geometry/rect2d.hpp"

#include <algorithm>
#include <map>
#include <string>
#include <vector>

namespace traff_model_tests
{
using traffxml::TraffFeed;
using traffxml::TraffMessage;

/// A message which was updated `minutes` after an arbitrary time. `origin` tells messages with the same ID apart.
TraffMessage MakeMessage(std::string const & id, int minutes, std::string const & origin)
{
  TraffMessage message;
  message.m_id = id;
  message.m_updateTime = *traffic::IsoTime::ParseIsoTime("2026-12-01T12:" + std::to_string(10 + minutes) + ":00Z");
  message.m_replaces.push_back(origin);
  return message;
}

/// Consolidates the feeds, and returns the origins of the remaining messages by ID.
std::map<std::string, std::string> Consolidate(std::vector<TraffFeed> feeds)
{
  traffxml::ConsolidateFeeds(feeds);
  TEST_LESS_OR_EQUAL(feeds.size(), 1, ());
  std::map<std::string, std::string> result;
  for (auto const & feed : feeds)
  {
    TEST(!feed.empty(), ());
    for (auto const & message : feed)
      TEST(result.emplace(message.m_id, message.m_replaces.front()).second, ("duplicate", message.m_id));
  }
  return result;
}

UNIT_TEST(ConsolidateFeeds)
{
  using Result = std::map<std::string, std::string>;

  TEST_EQUAL(Consolidate({}), Result(), ());
  TEST_EQUAL(Consolidate({{}, {}}), Result(), ());
  TEST_EQUAL(Consolidate({{}, {MakeMessage("1", 0, "a")}, {}}), Result({{"1", "a"}}), ());

  // The newer one is in the second feed, or in the first.
  TEST_EQUAL(Consolidate({{MakeMessage("1", 0, "a")}, {MakeMessage("1", 5, "b")}}), Result({{"1", "b"}}), ());
  TEST_EQUAL(Consolidate({{MakeMessage("1", 5, "a")}, {MakeMessage("1", 0, "b")}}), Result({{"1", "a"}}), ());
  // Same time: the one received later.
  TEST_EQUAL(Consolidate({{MakeMessage("1", 5, "a")}, {MakeMessage("1", 5, "b")}}), Result({{"1", "b"}}), ());

  // More feeds and other messages in between.
  TEST_EQUAL(Consolidate({{MakeMessage("1", 1, "a"), MakeMessage("2", 9, "a"), MakeMessage("3", 1, "a")},
                          {MakeMessage("4", 1, "b"), MakeMessage("3", 3, "b"), MakeMessage("1", 1, "b")},
                          {},
                          {MakeMessage("3", 2, "c"), MakeMessage("2", 9, "c")}}),
             Result({{"1", "b"}, {"2", "c"}, {"3", "b"}, {"4", "b"}}), ());
}
UNIT_TEST(FullFeedInfo_IsOutdated)
{
  auto const makeMessage = [](std::string const & id, std::string const & origin, double lon)
  {
    TraffMessage message;
    message.m_id = id;
    message.m_origin = origin;
    message.m_location.emplace();
    message.m_location->m_from.emplace();
    message.m_location->m_from->m_coordinates = {50.5, lon};
    message.m_location->m_to.emplace();
    message.m_location->m_to->m_coordinates = {50.5, lon + 0.2};
    return message;
  };
  traffxml::FullFeedInfo info;
  info.m_origin = "a";
  info.m_area = {m2::RectD(mercator::FromLatLon(50, 8), mercator::FromLatLon(51, 9)),
                 m2::RectD(mercator::FromLatLon(50, 11), mercator::FromLatLon(51, 12))};
  info.m_messageIds = {"1"};

  TEST(info.IsOutdated(makeMessage("2", "a", 8.5)), ());
  TEST(info.IsOutdated(makeMessage("2", "a", 11.5)), ("second area"));
  TEST(!info.IsOutdated(makeMessage("1", "a", 8.5)), ("still in the feed"));
  TEST(!info.IsOutdated(makeMessage("2", "b", 8.5)), ("other service"));
  TEST(!info.IsOutdated(makeMessage("2", "", 8.5)), ("unknown service, e.g. an app"));
  TEST(!info.IsOutdated(makeMessage("2", "a", 9.5)), ("not requested"));
  TEST(!info.IsOutdated(makeMessage("2", "a", 8.9)), ("partly outside"));
  TEST(!info.IsOutdated(makeMessage("2", "a", 8.0)), ("at the border"));

  auto withoutLocation = makeMessage("2", "a", 8.5);
  withoutLocation.m_location.reset();
  TEST(!info.IsOutdated(withoutLocation), ());

  info.m_origin.clear();
  TEST(!info.IsOutdated(makeMessage("2", "", 8.5)), ());
}
}  // namespace traff_model_tests
