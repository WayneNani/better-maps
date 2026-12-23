#include "testing/testing.hpp"

#include "traffxml/traffxml_tests/traff_test_support.hpp"

#include "traffxml/traff_model.hpp"
#include "traffxml/traff_model_xml.hpp"

#include "platform/platform.hpp"

#include "geometry/mercator.hpp"

#include "base/file_name_utils.hpp"

#include <pugixml.hpp>

#include <cstdint>
#include <optional>
#include <sstream>
#include <string>
#include <vector>

namespace traff_model_xml_tests
{
using traffxml::ResponseStatus;
using traffxml_tests::MakeMessageXml;
using traffxml_tests::MakeResponseXml;

UNIT_TEST(TraffXml_ParseResponseStatus)
{
  struct Case
  {
    std::string m_status;
    ResponseStatus m_expected;
  };
  Case const cases[] = {
      {"OK", ResponseStatus::Ok},
      {"INVALID", ResponseStatus::InvalidOperation},
      {"SUBSCRIPTION_REJECTED", ResponseStatus::SubscriptionRejected},
      {"NOT_COVERED", ResponseStatus::NotCovered},
      {"PARTIALLY_COVERED", ResponseStatus::PartiallyCovered},
      {"SUBSCRIPTION_UNKNOWN", ResponseStatus::SubscriptionUnknown},
      {"PUSH_REJECTED", ResponseStatus::PushRejected},
      {"INTERNAL_ERROR", ResponseStatus::InternalError},
      {"SOMETHING_ELSE", ResponseStatus::Invalid},
  };
  for (auto const & c : cases)
  {
    auto const response = traffxml::ParseResponse(MakeResponseXml(c.m_status));
    TEST_EQUAL(response.m_status, c.m_expected, (c.m_status));
    TEST(!response.m_feed, (c.m_status));
  }
}

UNIT_TEST(TraffXml_ParseResponseInvalidXml)
{
  TEST_EQUAL(traffxml::ParseResponse("").m_status, ResponseStatus::Invalid, ());
  TEST_EQUAL(traffxml::ParseResponse("<html>Bad gateway</html>").m_status, ResponseStatus::Invalid, ());
  TEST_EQUAL(traffxml::ParseResponse("<response/>").m_status, ResponseStatus::Invalid, ());
}

UNIT_TEST(TraffXml_ParseSubscribeResponse)
{
  // as sent by services/traff-server
  auto const response = traffxml::ParseResponse(
      MakeResponseXml("OK", R"(subscription_id="3f0c9a1e3f0c9a1e3f0c9a1e3f0c9a1e" timeout="3600")",
                      MakeMessageXml("de.autobahn.warning:1", R"(
      <event class="CONGESTION" type="CONGESTION_STATIONARY_TRAFFIC"></event>
      <event class="DELAY" type="DELAY_DELAY" q_duration="00:12"></event>)")));

  TEST_EQUAL(response.m_status, ResponseStatus::Ok, ());
  TEST_EQUAL(response.m_subscriptionId, "3f0c9a1e3f0c9a1e3f0c9a1e3f0c9a1e", ());
  TEST_EQUAL(response.m_timeout, 3600, ());
  TEST(response.m_feed, ());
  auto feed = response.m_feed.value();
  TEST_EQUAL(feed.size(), 1, ());

  auto & message = feed[0];
  TEST_EQUAL(message.m_id, "de.autobahn.warning:1", ());
  TEST(!message.m_cancellation, ());
  TEST(message.m_location, ());
  TEST(message.m_location->m_from, ());
  TEST(message.m_location->m_to, ());
  TEST_EQUAL(message.m_location->m_roadRef.value_or(""), "A 100", ());
  TEST_EQUAL(message.m_events.size(), 2, ());
  TEST(!message.IsExpired(traffic::IsoTime::Now()), ());

  auto const impact = message.GetTrafficImpact();
  TEST(impact, ());
  TEST_EQUAL(impact->m_speedGroup, traffic::SpeedGroup::G1, ());
  TEST_EQUAL(impact->m_delayMins, 12, ());
}

UNIT_TEST(TraffXml_ClosureImpactIsTempBlock)
{
  auto const response = traffxml::ParseResponse(MakeResponseXml(
      "OK", "",
      MakeMessageXml("de.autobahn.closure:1", R"(
      <event class="CONSTRUCTION" type="CONSTRUCTION_ROADWORKS"></event>
      <event class="RESTRICTION" type="RESTRICTION_CLOSED"></event>)")));
  TEST(response.m_feed, ());
  auto feed = response.m_feed.value();
  TEST_EQUAL(feed.size(), 1, ());
  // the unknown CONSTRUCTION_ROADWORKS event is skipped, the closure remains
  TEST_EQUAL(feed[0].m_events.size(), 1, ());
  auto const impact = feed[0].GetTrafficImpact();
  TEST(impact, ());
  TEST_EQUAL(impact->m_speedGroup, traffic::SpeedGroup::TempBlock, ());
}

// Documents current behavior (see FEATURES.md, Feature 4): event types the client does not know
// are skipped, and a message without any known event is dropped by the parser.
UNIT_TEST(TraffXml_MessageWithOnlyUnknownEventsIsDropped)
{
  auto const response = traffxml::ParseResponse(MakeResponseXml(
      "OK", "",
      MakeMessageXml("de.autobahn.roadworks:1", R"(
      <event class="CONSTRUCTION" type="CONSTRUCTION_ROADWORKS"></event>)")
          + MakeMessageXml("de.autobahn.warning:2", R"(
      <event class="CONGESTION" type="CONGESTION_QUEUE"></event>)")));
  TEST_EQUAL(response.m_status, ResponseStatus::Ok, ());
  TEST(response.m_feed, ());
  auto const & feed = response.m_feed.value();
  TEST_EQUAL(feed.size(), 1, ());
  TEST_EQUAL(feed[0].m_id, "de.autobahn.warning:2", ());
}

UNIT_TEST(TraffXml_EmptyFeed)
{
  auto const response = traffxml::ParseResponse(MakeResponseXml("OK", "", std::string()));
  TEST_EQUAL(response.m_status, ResponseStatus::Ok, ());
  TEST(response.m_feed, ());
  TEST(response.m_feed->empty(), ());
}

UNIT_TEST(TraffXml_FiltersToXml)
{
  std::vector<m2::RectD> rects = {
      m2::RectD(mercator::FromLatLon(52.3, 13.0), mercator::FromLatLon(52.7, 13.8)),
  };
  auto const xml = traffxml::FiltersToXml(rects);

  pugi::xml_document doc;
  TEST(doc.load_string(xml.c_str()), (xml));
  std::string const bbox = doc.child("filter").attribute("bbox").as_string();
  // minLat minLon maxLat maxLon
  std::vector<double> values;
  std::istringstream is(bbox);
  for (double v; is >> v;)
    values.push_back(v);
  TEST_EQUAL(values.size(), 4, (bbox));
  TEST_ALMOST_EQUAL_ABS(values[0], 52.3, 1e-4, (bbox));
  TEST_ALMOST_EQUAL_ABS(values[1], 13.0, 1e-4, (bbox));
  TEST_ALMOST_EQUAL_ABS(values[2], 52.7, 1e-4, (bbox));
  TEST_ALMOST_EQUAL_ABS(values[3], 13.8, 1e-4, (bbox));
}

// All sample feeds in data/test_data/traff must parse, and every message must be usable.
UNIT_TEST(TraffXml_ParseSampleFeeds)
{
  std::string const dir = base::JoinPath(GetPlatform().WritableDir(), "test_data", "traff");
  Platform::FilesList files;
  Platform::GetFilesByExt(dir, ".xml", files);
  TEST_GREATER_OR_EQUAL(files.size(), 5, (dir));

  for (auto const & file : files)
  {
    pugi::xml_document doc;
    TEST(doc.load_file(base::JoinPath(dir, file).c_str()), (file));
    traffxml::TraffFeed feed;
    TEST(traffxml::ParseTraff(doc, std::nullopt /* dataSource */, feed), (file));
    TEST(!feed.empty(), (file));
    for (auto & message : feed)
    {
      TEST(!message.m_id.empty(), (file));
      TEST(message.m_location, (file, message.m_id));
      TEST(!message.m_events.empty(), (file, message.m_id));
      TEST(message.GetTrafficImpact(), (file, message.m_id));
    }

    // round trip: generating XML and parsing it again yields the same messages
    pugi::xml_document generated;
    traffxml::GenerateTraff(feed, generated);
    traffxml::TraffFeed reparsed;
    TEST(traffxml::ParseTraff(generated, std::nullopt /* dataSource */, reparsed), (file));
    TEST_EQUAL(reparsed.size(), feed.size(), (file));
    for (size_t i = 0; i < feed.size(); ++i)
    {
      TEST_EQUAL(reparsed[i].m_id, feed[i].m_id, (file));
      TEST_EQUAL(reparsed[i].m_events.size(), feed[i].m_events.size(), (file));
    }
  }
}
namespace
{
std::string const kQueueEvent = R"(<event class="CONGESTION" type="CONGESTION_QUEUE"></event>)";

std::string Replace(std::string text, std::string const & from, std::string const & to)
{
  auto const pos = text.find(from);
  TEST_NOT_EQUAL(pos, std::string::npos, (from));
  return text.replace(pos, from.size(), to);
}

/// Parses a feed with a single event and returns that event.
traffxml::TraffEvent ParseEvent(std::string const & attributes)
{
  auto const response = traffxml::ParseResponse(MakeResponseXml(
      "OK", "", MakeMessageXml("1", R"(<event class="CONGESTION" type="CONGESTION_QUEUE" )" + attributes + "/>")));
  TEST(response.m_feed, (attributes));
  TEST_EQUAL(response.m_feed->size(), 1, (attributes));
  TEST_EQUAL(response.m_feed->front().m_events.size(), 1, (attributes));
  return response.m_feed->front().m_events.front();
}
}  // namespace

// Numbers come from a server. A value that does not fit is ignored; it must neither throw (the parser runs on a
// detached thread, an exception would terminate the app) nor wrap around.
UNIT_TEST(TraffXml_EventNumbersOutOfRange)
{
  auto const valid = ParseEvent(R"(length="1200" probability="80" speed="60" q_duration="01:30")");
  TEST_EQUAL(valid.m_length, std::optional<uint16_t>(1200), ());
  TEST_EQUAL(valid.m_probability, std::optional<uint8_t>(80), ());
  TEST_EQUAL(valid.m_speed, std::optional<uint8_t>(60), ());
  TEST_EQUAL(valid.m_qDurationMins, std::optional<uint16_t>(90), ());

  TEST_EQUAL(ParseEvent(R"(q_duration="2 h")").m_qDurationMins, std::optional<uint16_t>(120), ());
  TEST_EQUAL(ParseEvent(R"(q_duration="30 min")").m_qDurationMins, std::optional<uint16_t>(30), ());

  std::string const huge(40, '9');
  for (std::string const & value : {std::string("99999999999"), huge, "-" + huge, std::string("70000"),
                                    std::string("-1"), std::string("abc"), std::string("")})
  {
    auto const event = ParseEvent("length=\"" + value + "\" probability=\"" + value + "\" speed=\"" + value + "\"");
    TEST(!event.m_length, (value));
    TEST(!event.m_probability, (value));
    TEST(!event.m_speed, (value));
  }
  TEST(!ParseEvent(R"(speed="300")").m_speed, ());

  for (std::string const & value : {huge + ":30", huge + " h", huge + " min", std::string("99999 h"),
                                    std::string("99999 min"), std::string("2000:00")})
    TEST(!ParseEvent("q_duration=\"" + value + "\"").m_qDurationMins, (value));
}

UNIT_TEST(TraffXml_PointNumbersOutOfRange)
{
  auto const parseFrom = [](std::string const & from)
  {
    auto const xml = Replace(MakeMessageXml("1", kQueueEvent), "<from>+52.473796 +13.352521</from>", from);
    auto const response = traffxml::ParseResponse(MakeResponseXml("OK", "", xml));
    TEST(response.m_feed, (from));
    return *response.m_feed;
  };

  auto const valid = parseFrom(R"(<from distance="1.5">
      +52.473796 +13.352521
    </from>)");
  TEST_EQUAL(valid.size(), 1, ());
  TEST_EQUAL(valid[0].m_location->m_from->m_distance, std::optional<float>(1.5f), ());
  TEST_ALMOST_EQUAL_ABS(valid[0].m_location->m_from->m_coordinates.m_lat, 52.473796, 1e-9, ());
  TEST_ALMOST_EQUAL_ABS(valid[0].m_location->m_from->m_coordinates.m_lon, 13.352521, 1e-9, ());

  for (std::string const distance : {"1e999", "-1e999", "nan", "inf", "abc"})
  {
    auto const feed = parseFrom("<from distance=\"" + distance + "\">52.473796 13.352521</from>");
    TEST_EQUAL(feed.size(), 1, (distance));
    TEST(!feed[0].m_location->m_from->m_distance, (distance));
  }

  std::string const huge(400, '9');
  for (std::string const & coordinates : {huge + " 13.352521", "52.473796 " + huge, std::string("91.0 13.0"),
                                          std::string("52.0 181.0"), std::string("52.0"), std::string("+ -"),
                                          std::string(". ."), std::string("")})
    TEST(parseFrom("<from>" + coordinates + "</from>").empty(), (coordinates));
}

UNIT_TEST(TraffXml_BadMessageDoesNotAffectOthers)
{
  auto const good1 = MakeMessageXml("good:1", kQueueEvent);
  auto const good2 = MakeMessageXml("good:2", kQueueEvent);
  auto const badCoordinates = Replace(MakeMessageXml("bad:1", kQueueEvent), "+52.473796", std::string(400, '9'));
  // Very many digits are still a valid number of seconds.
  auto const longTime = Replace(MakeMessageXml("good:3", kQueueEvent), "Z\"", "." + std::string(100, '0') + "1Z\"");

  auto const response =
      traffxml::ParseResponse(MakeResponseXml("OK", "", good1 + badCoordinates + longTime + good2));
  TEST_EQUAL(response.m_status, ResponseStatus::Ok, ());
  TEST(response.m_feed, ());
  std::vector<std::string> ids;
  for (auto const & message : *response.m_feed)
    ids.push_back(message.m_id);
  TEST_EQUAL(ids, std::vector<std::string>({"good:1", "good:3", "good:2"}), ());
}

UNIT_TEST(TraffXml_TimeoutOutOfRange)
{
  for (std::string const timeout : {"99999999999999999999999", "-1", "4294967296", "abc", ""})
  {
    auto const response =
        traffxml::ParseResponse(MakeResponseXml("OK", "subscription_id=\"1\" timeout=\"" + timeout + "\""));
    TEST_EQUAL(response.m_status, ResponseStatus::Ok, (timeout));
    TEST_EQUAL(response.m_timeout, 0, (timeout));
  }
}

// Regular expressions run on strings from the server, which can be arbitrarily long.
UNIT_TEST(TraffXml_VeryLongAttributes)
{
  std::string const digits(2'000'000, '1');
  std::string const spaces(2'000'000, ' ');

  TEST(!ParseEvent("q_duration=\"" + digits + "\"").m_qDurationMins, ());
  TEST(!ParseEvent("q_duration=\"1" + spaces + "x\"").m_qDurationMins, ());
  TEST(!ParseEvent("speed=\"" + digits + "\"").m_speed, ());

  auto const message = MakeMessageXml("1", kQueueEvent);
  for (auto const & xml : {Replace(message, "+52.473796", digits), Replace(message, "+52.473796 ", "1" + spaces + "x"),
                           Replace(message, "Z\"", digits + "\"") /* receive_time */})
  {
    auto const response = traffxml::ParseResponse(MakeResponseXml("OK", "", xml));
    TEST_EQUAL(response.m_status, ResponseStatus::Ok, ());
    TEST(response.m_feed, ());
  }
}

// The cache file is written by GenerateTraff() and read by ParseTraff(): the location must survive unchanged, as it
// decides whether a message from the server needs to be decoded again.
UNIT_TEST(TraffXml_LocationRoundTrip)
{
  auto const xml = Replace(MakeMessageXml("1", kQueueEvent), "road_ref=\"A 100\"", "road_name=\"Stadtring\"");
  auto const response = traffxml::ParseResponse(MakeResponseXml("OK", "", xml));
  TEST(response.m_feed, ());
  TEST_EQUAL(response.m_feed->size(), 1, ());

  pugi::xml_document generated;
  traffxml::GenerateTraff(*response.m_feed, generated);
  traffxml::TraffFeed reparsed;
  TEST(traffxml::ParseTraff(generated, std::nullopt /* dataSource */, reparsed), ());
  TEST_EQUAL(reparsed.size(), 1, ());

  TEST_EQUAL(reparsed[0].m_location->m_roadName, std::optional<std::string>("Stadtring"), ());
  TEST(*reparsed[0].m_location == *response.m_feed->front().m_location, ());
}
}  // namespace traff_model_xml_tests
