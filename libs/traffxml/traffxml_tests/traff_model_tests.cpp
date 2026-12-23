#include "testing/testing.hpp"

#include "traffxml/traff_model.hpp"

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
}  // namespace traff_model_tests
