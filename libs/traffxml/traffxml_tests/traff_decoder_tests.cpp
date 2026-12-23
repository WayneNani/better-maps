// Tests of the decoder with real maps. They need Germany_Berlin.mwm in $TRAFF_E2E_MAPS_DIR (default
// ~/.cache/bettermaps-maps, see tools/better-maps/traffic-e2e.sh) and are skipped without it.

#include "testing/testing.hpp"

#include "traffxml/traff_decoder.hpp"
#include "traffxml/traff_model.hpp"

#include "storage/country_info_getter.hpp"
#include "storage/country_parent_getter.hpp"

#include "routing_common/car_model.hpp"

#include "indexer/classificator_loader.hpp"
#include "indexer/data_source.hpp"
#include "indexer/feature.hpp"
#include "indexer/feature_processor.hpp"
#include "indexer/road_shields_parser.hpp"

#include "platform/local_country_file.hpp"
#include "platform/platform.hpp"

#include "geometry/mercator.hpp"

#include "base/file_name_utils.hpp"
#include "base/logging.hpp"
#include "base/timer.hpp"

#include <cstdlib>
#include <map>
#include <memory>
#include <string>
#include <vector>

namespace traff_decoder_tests
{
using traffxml::TraffMessage;

std::string GetMapsDir()
{
  if (char const * dir = std::getenv("TRAFF_E2E_MAPS_DIR"))
    return dir;
  char const * home = std::getenv("HOME");
  return home ? base::JoinPath(home, ".cache", "bettermaps-maps") : "";
}

TraffMessage MakeMessage(std::string const & id, ms::LatLon const & from, ms::LatLon const & to,
                         std::string const & roadRef, traffxml::EventType type)
{
  TraffMessage message;
  message.m_id = id;
  message.m_expirationTime = traffic::IsoTime::SecondsFromNow(3600);
  message.m_location.emplace();
  message.m_location->m_from.emplace();
  message.m_location->m_from->m_coordinates = from;
  message.m_location->m_to.emplace();
  message.m_location->m_to->m_coordinates = to;
  message.m_location->m_roadRef = roadRef;
  message.m_location->m_directionality = traffxml::Directionality::OneDirection;
  traffxml::TraffEvent event;
  event.m_class = type == traffxml::EventType::RestrictionClosed ? traffxml::EventClass::Restriction
                                                                 : traffxml::EventClass::Congestion;
  event.m_type = type;
  message.m_events.push_back(event);
  return message;
}

class DecoderTest
{
public:
  DecoderTest()
  {
    classificator::Load();
    m_countryInfoGetter = storage::CountryInfoReader::CreateCountryInfoGetter(GetPlatform());
    m_decoder = std::make_unique<traffxml::DefaultTraffDecoder>(
        m_dataSource, [this]() -> storage::CountryInfoGetter const & { return *m_countryInfoGetter; },
        [this](std::string const & id) { return m_countryParentGetter(id); }, m_messageCache);
  }

  /// Returns false if the map is not available, in which case the test should be skipped.
  bool RegisterMap(std::string const & name)
  {
    auto const dir = GetMapsDir();
    if (dir.empty() || !Platform::IsFileExistsByFullPath(base::JoinPath(dir, name + DATA_FILE_EXTENSION)))
    {
      LOG(LWARNING, ("No map", name, "in", dir, "- skipping test"));
      return false;
    }
    platform::LocalCountryFile file(dir, platform::CountryFile(name), 0 /* version */);
    auto const result = m_dataSource.RegisterMap(file);
    TEST_EQUAL(result.second, MwmSet::RegResult::Success, ());
    m_mwmPath = file.GetPath(MapFileType::Map);
    return true;
  }

  /// Returns up to `count` messages which refer to major roads all over the registered map.
  std::vector<TraffMessage> MakeMessagesFromMap(size_t count) const
  {
    std::vector<TraffMessage> all;
    feature::ForEachFeature(m_mwmPath, [&all](FeatureType & ft, uint32_t index)
    {
      if (ft.GetGeomType() != feature::GeomType::Line)
        return;
      auto const type = routing::CarModel::AllLimitsInstance().GetHighwayType(feature::TypesHolder(ft));
      if (!type || (*type != routing::HighwayType::HighwayMotorway && *type != routing::HighwayType::HighwayPrimary))
        return;
      auto const refs = ftypes::GetRoadShieldsNames(ft);
      if (refs.empty())
        return;
      ft.ParseGeometry(FeatureType::BEST_GEOMETRY);
      auto const from = ft.GetPoint(0);
      auto const to = ft.GetPoint(ft.GetPointsCount() - 1);
      if (mercator::DistanceOnEarth(from, to) < 400.0)
        return;
      all.push_back(MakeMessage(
          "map:" + std::to_string(index), mercator::ToLatLon(from), mercator::ToLatLon(to), refs.front(),
          all.size() % 2 == 0 ? traffxml::EventType::RestrictionClosed : traffxml::EventType::CongestionQueue));
    });

    if (all.size() <= count)
      return all;
    std::vector<TraffMessage> result;
    for (size_t i = 0; i < count; ++i)
      result.push_back(all[i * all.size() / count]);
    return result;
  }

protected:
  FrozenDataSource m_dataSource;
  std::unique_ptr<storage::CountryInfoGetter> m_countryInfoGetter;
  storage::CountryParentGetter m_countryParentGetter;
  std::map<std::string, TraffMessage> m_messageCache;
  std::string m_mwmPath;
  std::unique_ptr<traffxml::DefaultTraffDecoder> m_decoder;
};

// The first feed can arrive before any map is downloaded.
UNIT_CLASS_TEST(DecoderTest, TraffDecoder_NoMaps)
{
  auto message =
      MakeMessage("1", {52.473796, 13.352521}, {52.470269, 13.374053}, "A 100", traffxml::EventType::CongestionQueue);
  m_decoder->DecodeMessage(message);
  TEST(message.m_decoded.empty(), ());
}

// Traffic is usually switched on before the first map is there.
UNIT_CLASS_TEST(DecoderTest, TraffDecoder_FirstMapRegisteredLater)
{
  auto message =
      MakeMessage("1", {52.473796, 13.352521}, {52.470269, 13.374053}, "A 100", traffxml::EventType::CongestionQueue);
  m_decoder->DecodeMessage(message);
  TEST(message.m_decoded.empty(), ());
  if (!RegisterMap("Germany_Berlin"))
    return;
  m_decoder->DecodeMessage(message);
  TEST(!message.m_decoded.empty(), ());
}

// Segments are reused from the message cache if only the event changed. Their map may be gone by then.
UNIT_CLASS_TEST(DecoderTest, TraffDecoder_MapRemovedBeforeImpactChange)
{
  if (!RegisterMap("Germany_Berlin"))
    return;
  auto message =
      MakeMessage("1", {52.473796, 13.352521}, {52.470269, 13.374053}, "A 100", traffxml::EventType::CongestionQueue);
  m_decoder->DecodeMessage(message);
  TEST(!message.m_decoded.empty(), ());
  m_messageCache.insert_or_assign(message.m_id, message);

  m_dataSource.DeregisterMap(platform::CountryFile("Germany_Berlin"));

  message.m_decoded.clear();
  message.m_events.front().m_class = traffxml::EventClass::Delay;
  message.m_events.front().m_type = traffxml::EventType::DelayDelay;
  message.m_events.front().m_qDurationMins = 30;
  message.m_events.front().m_speed = 50;
  m_decoder->DecodeMessage(message);
}

UNIT_CLASS_TEST(DecoderTest, TraffDecoder_ManyMessages)
{
  if (!RegisterMap("Germany_Berlin"))
    return;
  auto messages = MakeMessagesFromMap(60);
  TEST_GREATER(messages.size(), 30, ());

  base::Timer timer;
  size_t decoded = 0;
  size_t segments = 0;
  size_t hash = 0;
  for (auto & message : messages)
  {
    m_decoder->DecodeMessage(message);
    if (!message.m_decoded.empty())
      ++decoded;
    for (auto const & [mwmId, coloring] : message.m_decoded)
      for (auto const & [segment, speedGroup] : coloring)
      {
        ++segments;
        hash = hash * 31 + segment.GetFid() * 7 + segment.GetIdx() * 5 + segment.GetDir() * 3 +
               static_cast<size_t>(speedGroup);
      }
  }
  LOG(LINFO, ("Decoded", decoded, "of", messages.size(), "messages to", segments, "segments in",
              timer.ElapsedMilliseconds(), "ms, hash", hash));
  TEST_GREATER(decoded, messages.size() * 3 / 4, ());
}

// The graphs of the maps are kept for the next message, but not longer.
UNIT_CLASS_TEST(DecoderTest, TraffDecoder_KeepsAndReleasesGraphs)
{
  if (!RegisterMap("Germany_Berlin"))
    return;
  auto const message =
      MakeMessage("1", {52.473796, 13.352521}, {52.470269, 13.374053}, "A 100", traffxml::EventType::CongestionQueue);
  auto const mapInfo = m_dataSource.GetMwmIdByCountryFile(platform::CountryFile("Germany_Berlin")).GetInfo();

  auto first = message;
  m_decoder->DecodeMessage(first);
  TEST(!first.m_decoded.empty(), ());
  TEST_EQUAL(m_decoder->GetKeptGraphsCount(), 1, ());

  // Same result with the graphs of the previous message.
  auto second = message;
  m_decoder->DecodeMessage(second);
  TEST(second.m_decoded == first.m_decoded, ());

  // A map can only be closed after it was released.
  m_dataSource.DeregisterMap(platform::CountryFile("Germany_Berlin"));
  TEST_EQUAL(mapInfo->GetStatus(), MwmInfo::STATUS_MARKED_TO_DEREGISTER, ());
  m_decoder->ReleaseMapData();
  TEST_EQUAL(m_decoder->GetKeptGraphsCount(), 0, ());
  TEST_EQUAL(mapInfo->GetStatus(), MwmInfo::STATUS_DEREGISTERED, ());

  auto withoutMap = message;
  m_decoder->DecodeMessage(withoutMap);
  TEST(withoutMap.m_decoded.empty(), ());
}

// Maps are updated and deleted while the queue is being processed.
UNIT_CLASS_TEST(DecoderTest, TraffDecoder_MapReplacedWhileInUse)
{
  if (!RegisterMap("Germany_Berlin"))
    return;
  auto const message =
      MakeMessage("1", {52.473796, 13.352521}, {52.470269, 13.374053}, "A 100", traffxml::EventType::CongestionQueue);
  auto const oldInfo = m_dataSource.GetMwmIdByCountryFile(platform::CountryFile("Germany_Berlin")).GetInfo();
  auto first = message;
  m_decoder->DecodeMessage(first);
  TEST(!first.m_decoded.empty(), ());

  m_dataSource.DeregisterMap(platform::CountryFile("Germany_Berlin"));
  TEST_EQUAL(oldInfo->GetStatus(), MwmInfo::STATUS_MARKED_TO_DEREGISTER, ());
  auto withoutMap = message;
  m_decoder->DecodeMessage(withoutMap);
  TEST(withoutMap.m_decoded.empty(), ());
  TEST_EQUAL(oldInfo->GetStatus(), MwmInfo::STATUS_DEREGISTERED, ("the next message releases the old map"));

  TEST(RegisterMap("Germany_Berlin"), ());
  auto second = message;
  m_decoder->DecodeMessage(second);
  TEST_EQUAL(second.m_decoded.size(), 1, ());
  TEST(second.m_decoded.begin()->first.IsAlive(), ());
  TEST(second.m_decoded.begin()->second == first.m_decoded.begin()->second, ());
}
}  // namespace traff_decoder_tests
