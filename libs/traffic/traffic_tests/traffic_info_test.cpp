#include "testing/testing.hpp"

#include "traffic/speed_groups.hpp"
#include "traffic/traffic_info.hpp"

#include "platform/local_country_file.hpp"
#include "platform/platform_tests_support/writable_dir_changer.hpp"

#include "indexer/mwm_set.hpp"

#include <algorithm>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

using namespace std;

namespace traffic
{
namespace
{
string const & kMapTestDir = "traffic-test";

class TestMwmSet : public MwmSet
{
protected:
  // MwmSet overrides:
  unique_ptr<MwmInfo> CreateInfo(platform::LocalCountryFile const &) const override
  {
    unique_ptr<MwmInfo> info(new MwmInfo());
    info->m_version.SetFormat(version::Format::lastFormat);
    return info;
  }

  unique_ptr<MwmValue> CreateValue(MwmInfo & info) const override { return make_unique<MwmValue>(info.GetLocalFile()); }
};
}  // namespace

/*
 * TODO Inherited from MWM/OM, no longer works with TraFF logic (API logic changed).
 * Leaving it here for now, maybe we can derive some TraFF tests from it.
 * This tests retrieval of traffic information from the server.
 */
/*
UNIT_TEST(TrafficInfo_RemoteFile)
{
  WritableDirChanger writableDirChanger(kMapTestDir);
  {
    TestMwmSet mwmSet;
    auto const & r =
        mwmSet.Register(platform::LocalCountryFile::MakeForTesting("traffic_data_test"));
    TrafficInfo trafficInfo(r.first, r.first.GetInfo()->GetVersion());
    string etag;
    TEST(trafficInfo.ReceiveTrafficData(etag), ());
  }
  {
    TestMwmSet mwmSet;
    auto const & r =
        mwmSet.Register(platform::LocalCountryFile::MakeForTesting("traffic_data_test2"));
    TrafficInfo trafficInfo(r.first, r.first.GetInfo()->GetVersion());
    string etag;
    TEST(!trafficInfo.ReceiveTrafficData(etag), ());
  }
  {
    TestMwmSet mwmSet;
    auto const & r =
        mwmSet.Register(platform::LocalCountryFile::MakeForTesting("traffic_data_test", 101010));
    TrafficInfo trafficInfo(r.first, r.first.GetInfo()->GetVersion());
    string etag;
    TEST(trafficInfo.ReceiveTrafficData(etag), ());
  }
}
*/

/*
 * TODO Inherited from MWM/OM, no longer works with TraFF logic (API logic changed).
 * Leaving it here for now, maybe we can derive some TraFF tests from it.
 * This tests serialization of traffic data to files and reading it back, results should be
 * identical and satisfy whatever constraints there are in the app.
 */
/*
UNIT_TEST(TrafficInfo_Serialization)
{
  TrafficInfo::Coloring coloring = {
      {TrafficInfo::RoadSegmentId(0, 0, 0), SpeedGroup::G0},

      {TrafficInfo::RoadSegmentId(1, 0, 0), SpeedGroup::G1},
      {TrafficInfo::RoadSegmentId(1, 0, 1), SpeedGroup::G3},

      {TrafficInfo::RoadSegmentId(5, 0, 0), SpeedGroup::G2},
      {TrafficInfo::RoadSegmentId(5, 0, 1), SpeedGroup::G2},
      {TrafficInfo::RoadSegmentId(5, 1, 0), SpeedGroup::G2},
      {TrafficInfo::RoadSegmentId(5, 1, 1), SpeedGroup::G5},

      {TrafficInfo::RoadSegmentId(4294967295, 0, 0), SpeedGroup::TempBlock},
  };

  vector<TrafficInfo::RoadSegmentId> keys;
  vector<SpeedGroup> values;
  for (auto const & kv : coloring)
  {
    keys.push_back(kv.first);
    values.push_back(kv.second);
  }

  {
    vector<uint8_t> buf;
    TrafficInfo::SerializeTrafficKeys(keys, buf);

    vector<TrafficInfo::RoadSegmentId> deserializedKeys;
    TrafficInfo::DeserializeTrafficKeys(buf, deserializedKeys);

    TEST(is_sorted(keys.begin(), keys.end()), ());
    TEST(is_sorted(deserializedKeys.begin(), deserializedKeys.end()), ());
    TEST_EQUAL(keys, deserializedKeys, ());
  }

  {
    vector<uint8_t> buf;
    TrafficInfo::SerializeTrafficValues(values, buf);

    vector<SpeedGroup> deserializedValues;
    TrafficInfo::DeserializeTrafficValues(buf, deserializedValues);
    TEST_EQUAL(values, deserializedValues, ());
  }
}
*/

/*
 * TODO Inherited from MWM/OM, no longer works with TraFF logic (API logic changed).
 * Leaving it here for now, maybe we can derive some TraFF tests from it.
 * This tests processing of updated traffic data.
 */
/*
UNIT_TEST(TrafficInfo_UpdateTrafficData)
{
  vector<TrafficInfo::RoadSegmentId> const keys = {
      TrafficInfo::RoadSegmentId(0, 0, 0),

      TrafficInfo::RoadSegmentId(1, 0, 0),
      TrafficInfo::RoadSegmentId(1, 0, 1),
  };

  vector<SpeedGroup> const values1 = {
      SpeedGroup::G1,
      SpeedGroup::G2,
      SpeedGroup::G3,
  };

  vector<SpeedGroup> const values2 = {
      SpeedGroup::G4,
      SpeedGroup::G5,
      SpeedGroup::Unknown,
  };

  TrafficInfo info;
  info.SetTrafficKeysForTesting(keys);

  TEST(info.UpdateTrafficData(values1), ());
  for (size_t i = 0; i < keys.size(); ++i)
    TEST_EQUAL(info.GetSpeedGroup(keys[i]), values1[i], ());

  TEST(info.UpdateTrafficData(values2), ());
  for (size_t i = 0; i < keys.size(); ++i)
    TEST_EQUAL(info.GetSpeedGroup(keys[i]), values2[i], ());
}
*/

UNIT_TEST(UpdateColorings_OnlyChanges)
{
  TestMwmSet mwmSet;
  auto const a = mwmSet.Register(platform::LocalCountryFile::MakeForTesting("a")).first;
  auto const b = mwmSet.Register(platform::LocalCountryFile::MakeForTesting("b")).first;
  auto const c = mwmSet.Register(platform::LocalCountryFile::MakeForTesting("c")).first;

  auto const now = IsoTime::Now();
  auto const make = [&now](SpeedGroup unconditional, SpeedGroup conditional)
  {
    auto coloring = make_shared<TrafficInfo::Coloring>();
    coloring->m_unconditional[{1, 0, 0}] = unconditional;
    coloring->m_conditional[Condition(now, {})][{2, 0, 0}] = conditional;
    return coloring;
  };

  AllMwmTrafficInfo current;
  AllMwmTrafficInfo updated = {{a, make(SpeedGroup::G1, SpeedGroup::G2)}, {b, make(SpeedGroup::G1, SpeedGroup::G2)}};
  auto changes = UpdateColorings(current, updated);
  TEST_EQUAL(changes.size(), 2, ());
  TEST_EQUAL(current.size(), 2, ());
  auto const unchanged = current[a];

  // Equal contents, but new objects.
  updated = {{a, make(SpeedGroup::G1, SpeedGroup::G2)}, {b, make(SpeedGroup::G1, SpeedGroup::G2)}};
  TEST(UpdateColorings(current, updated).empty(), ());
  TEST_EQUAL(updated[a], unchanged, ("the data is shared"));

  // One changed (just a condition), one removed, one added.
  updated = {{b, make(SpeedGroup::G1, SpeedGroup::TempBlock)}, {c, make(SpeedGroup::G1, SpeedGroup::G2)}};
  changes = UpdateColorings(current, updated);
  TEST_EQUAL(changes.size(), 3, ());
  TEST(changes[a] == nullptr, ());
  TEST_EQUAL(changes[b], updated[b], ());
  TEST_EQUAL(changes[c], updated[c], ());
  TEST(current == updated, ());
}
}  // namespace traffic
