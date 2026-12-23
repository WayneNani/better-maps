#include "routing/index_graph_loader.hpp"

#include "routing/data_source.hpp"
#include "routing/geometry.hpp"
#include "routing/index_graph_serialization.hpp"
#include "routing/restriction_loader.hpp"
#include "routing/road_access.hpp"
#include "routing/road_access_serialization.hpp"
#include "routing/road_penalty.hpp"
#include "routing/road_penalty_serialization.hpp"
#include "routing/route.hpp"
#include "routing/segment.hpp"
#include "routing/speed_camera_ser_des.hpp"

#include "indexer/mwm_set.hpp"

#include "coding/files_container.hpp"
#include "coding/reader.hpp"

#include "base/assert.hpp"
#include "base/exception.hpp"
#include "base/logging.hpp"
#include "base/stl_helpers.hpp"
#include "base/timer.hpp"

#include "defines.hpp"

#include <algorithm>
#include <atomic>
#include <map>
#include <thread>
#include <unordered_map>

#include "3party/ankerl/unordered_dense.h"

namespace routing
{
namespace
{
using namespace std;

// Loading routing sections is mostly decoding (CPU), on a phone ~0.15-0.4 s per mwm. Bonn - Nuremberg on desktop:
// 6 sections in 0.50 s with 1 thread, 0.33 s with 2, 0.21 s with 4 (but glibc keeps ~40/~80 MB more RSS in the
// arenas of the threads).
size_t constexpr kMaxLoadingThreads = 4;

class IndexGraphLoaderImpl final : public IndexGraphLoader
{
  using VehicleModelPtrT = GeometryLoader::VehicleModelPtrT;

public:
  IndexGraphLoaderImpl(VehicleType vehicleType, bool loadAltitudes,
                       shared_ptr<VehicleModelFactoryInterface> vehicleModelFactory,
                       shared_ptr<EdgeEstimator> estimator, MwmDataSource & dataSource, RoutingOptions routingOptions,
                       TimeGetterT timeGetter)
    : m_vehicleType(vehicleType)
    , m_loadAltitudes(loadAltitudes)
    , m_dataSource(dataSource)
    , m_vehicleModelFactory(std::move(vehicleModelFactory))
    , m_estimator(std::move(estimator))
    , m_avoidRoutingOptions(routingOptions)
  {
    CHECK(m_vehicleModelFactory, ());
    CHECK(m_estimator, ());

    if (timeGetter)
      m_currentTimeGetter = std::move(timeGetter);
  }

  // IndexGraphLoader overrides:
  IndexGraph & GetIndexGraph(NumMwmId numMwmId) override;
  Geometry & GetGeometry(NumMwmId numMwmId) override;
  void LoadIndexGraphs(vector<NumMwmId> const & numMwmIds) override;
  vector<RouteSegment::SpeedCamera> GetSpeedCameraInfo(Segment const & segment) override;
  void Clear() override;
  size_t GetLoadedCount() const override
  {
    return count_if(m_graphs.begin(), m_graphs.end(), [](auto const & kv) { return kv.second.m_graph != nullptr; });
  }

private:
  using GeometryPtrT = shared_ptr<Geometry>;
  GeometryPtrT CreateGeometry(NumMwmId numMwmId);
  using GraphPtrT = unique_ptr<IndexGraph>;
  GraphPtrT CreateIndexGraph(NumMwmId numMwmId, GeometryPtrT & geometry);
  /// Reads only the mwm of |handle|, so graphs of different mwms may be created in parallel.
  /// |vehicleModel| is needed if |geometry| is not created yet.
  GraphPtrT CreateIndexGraph(MwmSet::MwmHandle const & handle, VehicleModelPtrT const & vehicleModel,
                             GeometryPtrT & geometry) const;

  VehicleType m_vehicleType;
  bool m_loadAltitudes;
  MwmDataSource & m_dataSource;
  shared_ptr<VehicleModelFactoryInterface> m_vehicleModelFactory;
  shared_ptr<EdgeEstimator> m_estimator;

  struct GraphAttrs
  {
    GeometryPtrT m_geometry;
    // May be nullptr, because it has "lazy" loading.
    GraphPtrT m_graph;
  };
  std::unordered_map<NumMwmId, GraphAttrs> m_graphs;

  ankerl::unordered_dense::map<NumMwmId, SpeedCamerasMapT> m_cachedCameras;
  SpeedCamerasMapT const & ReceiveSpeedCamsFromMwm(NumMwmId numMwmId);

  RoutingOptions m_avoidRoutingOptions;
  std::function<time_t()> m_currentTimeGetter = [time = GetCurrentTimestamp()]() { return time; };
};

IndexGraph & IndexGraphLoaderImpl::GetIndexGraph(NumMwmId numMwmId)
{
  auto res = m_graphs.try_emplace(numMwmId, GraphAttrs());
  if (res.second || res.first->second.m_graph == nullptr)
  {
    // Create graph using (or initializing) existing geometry.
    res.first->second.m_graph = CreateIndexGraph(numMwmId, res.first->second.m_geometry);
  }
  return *(res.first->second.m_graph);
}

Geometry & IndexGraphLoaderImpl::GetGeometry(NumMwmId numMwmId)
{
  auto res = m_graphs.try_emplace(numMwmId, GraphAttrs());
  if (res.second || !res.first->second.m_geometry)
  {
    // Create geometry only, graph stays nullptr.
    res.first->second.m_geometry = CreateGeometry(numMwmId);
  }
  return *(res.first->second.m_geometry);
}

SpeedCamerasMapT const & IndexGraphLoaderImpl::ReceiveSpeedCamsFromMwm(NumMwmId numMwmId)
{
  auto res = m_cachedCameras.try_emplace(numMwmId, SpeedCamerasMapT{});
  if (res.second)
    (void)ReadSpeedCamsFromMwm(m_dataSource.GetMwmValue(numMwmId), res.first->second);
  return res.first->second;
}

vector<RouteSegment::SpeedCamera> IndexGraphLoaderImpl::GetSpeedCameraInfo(Segment const & segment)
{
  SpeedCamerasMapT const & camerasMap = ReceiveSpeedCamsFromMwm(segment.GetMwmId());
  auto it = camerasMap.find({segment.GetFeatureId(), segment.GetSegmentIdx()});
  if (it == camerasMap.end())
    return {};

  auto cameras = it->second;
  base::SortUnique(cameras, std::less<RouteSegment::SpeedCamera>(),
                   [](auto const & l, auto const & r) { return l.EqualCoef(r); });

  // Cameras stored from beginning to ending of segment. So if we go at segment in backward direction,
  // we should read cameras in reverse sequence too.
  if (!segment.IsForward())
    std::reverse(cameras.begin(), cameras.end());

  return cameras;
}

IndexGraphLoaderImpl::GraphPtrT IndexGraphLoaderImpl::CreateIndexGraph(NumMwmId numMwmId, GeometryPtrT & geometry)
{
  MwmSet::MwmHandle const & handle = m_dataSource.GetHandle(numMwmId);
  VehicleModelPtrT vehicleModel;
  if (!geometry)
    vehicleModel = m_vehicleModelFactory->GetVehicleModelForCountry(handle.GetValue()->GetCountryFileName());
  return CreateIndexGraph(handle, vehicleModel, geometry);
}

IndexGraphLoaderImpl::GraphPtrT IndexGraphLoaderImpl::CreateIndexGraph(MwmSet::MwmHandle const & handle,
                                                                       VehicleModelPtrT const & vehicleModel,
                                                                       GeometryPtrT & geometry) const
{
  MwmValue const * value = handle.GetValue();

  try
  {
    base::Timer timer;

    if (!geometry)
      geometry = make_shared<Geometry>(GeometryLoader::Create(handle, vehicleModel, m_loadAltitudes));

    auto graph = make_unique<IndexGraph>(geometry, m_estimator, m_avoidRoutingOptions, &value->GetRegionData());
    graph->SetCurrentTimeGetter(m_currentTimeGetter);
    DeserializeIndexGraph(*value, m_vehicleType, *graph);

    LOG(LINFO,
        (ROUTING_FILE_TAG, "section for", value->GetCountryFileName(), "loaded in", timer.ElapsedSeconds(), "seconds"));
    return graph;
  }
  catch (RootException const & ex)
  {
    LOG(LERROR, ("Error reading graph for", value->m_file));
    throw;
  }
}

void IndexGraphLoaderImpl::LoadIndexGraphs(vector<NumMwmId> const & numMwmIds)
{
  // The handles, the vehicle models and the slots of the graphs are taken on this thread. Each task reads only its
  // own mwm (the readers of an mwm share a cache), and this thread waits for all of them.
  struct Task
  {
    MwmSet::MwmHandle const * m_handle = nullptr;
    VehicleModelPtrT m_vehicleModel;
    GraphAttrs * m_attrs = nullptr;
  };
  vector<Task> tasks;
  for (NumMwmId const id : numMwmIds)
  {
    if (auto const it = m_graphs.find(id); it != m_graphs.end() && it->second.m_graph)
      continue;

    Task task;
    try
    {
      task.m_handle = &m_dataSource.GetHandle(id);
    }
    catch (RootException const &)
    {
      // GetIndexGraph() throws when the graph is needed.
      continue;
    }

    auto & attrs = m_graphs[id];
    if (!attrs.m_geometry)
    {
      task.m_vehicleModel =
          m_vehicleModelFactory->GetVehicleModelForCountry(task.m_handle->GetValue()->GetCountryFileName());
    }
    task.m_attrs = &attrs;
    tasks.push_back(std::move(task));
  }

  if (tasks.empty())
    return;

  base::Timer timer;
  atomic<size_t> next = 0;
  auto const work = [&]()
  {
    for (size_t i = next++; i < tasks.size(); i = next++)
    {
      auto & task = tasks[i];
      try
      {
        task.m_attrs->m_graph = CreateIndexGraph(*task.m_handle, task.m_vehicleModel, task.m_attrs->m_geometry);
      }
      catch (RootException const &)
      {
        // GetIndexGraph() tries again and throws when the graph is needed.
      }
    }
  };

  size_t const threadsCount = min({tasks.size(), kMaxLoadingThreads, max<size_t>(thread::hardware_concurrency(), 1)});
  vector<thread> threads;
  for (size_t i = 1; i < threadsCount; ++i)
    threads.emplace_back(work);
  work();
  for (auto & t : threads)
    t.join();

  LOG(LINFO,
      (tasks.size(), "routing sections loaded with", threadsCount, "threads in", timer.ElapsedSeconds(), "seconds"));
}

IndexGraphLoaderImpl::GeometryPtrT IndexGraphLoaderImpl::CreateGeometry(NumMwmId numMwmId)
{
  MwmSet::MwmHandle const & handle = m_dataSource.GetHandle(numMwmId);
  MwmValue const * value = handle.GetValue();

  auto vehicleModel = m_vehicleModelFactory->GetVehicleModelForCountry(value->GetCountryFileName());
  return make_shared<Geometry>(GeometryLoader::Create(handle, std::move(vehicleModel), m_loadAltitudes));
}

void IndexGraphLoaderImpl::Clear()
{
  m_graphs.clear();
}

}  // namespace

bool ReadSpeedCamsFromMwm(MwmValue const & mwmValue, SpeedCamerasMapT & camerasMap)
{
  try
  {
    auto reader = mwmValue.m_cont.GetReader(CAMERAS_INFO_FILE_TAG);
    ReaderSource src(reader);
    DeserializeSpeedCamsFromMwm(src, camerasMap);
    return true;
  }
  catch (Reader::OpenException const &)
  {
    LOG(LWARNING, (CAMERAS_INFO_FILE_TAG "section not found in", mwmValue.GetCountryFileName()));
  }
  catch (Reader::Exception const & e)
  {
    LOG(LERROR,
        ("Error while reading", CAMERAS_INFO_FILE_TAG, "section in", mwmValue.GetCountryFileName(), ":", e.Msg()));
  }
  return false;
}

bool ReadRoadAccessFromMwm(MwmValue const & mwmValue, VehicleType vehicleType, RoadAccess & roadAccess)
{
  try
  {
    auto const reader = mwmValue.m_cont.GetReader(ROAD_ACCESS_FILE_TAG);
    ReaderSource src(reader);
    RoadAccessSerializer::Deserialize(src, vehicleType, roadAccess);
    return true;
  }
  catch (Reader::OpenException const &)
  {
    LOG(LWARNING, (ROAD_ACCESS_FILE_TAG, "section not found in", mwmValue.GetCountryFileName()));
  }
  catch (Reader::Exception const & e)
  {
    LOG(LERROR,
        ("Error while reading", ROAD_ACCESS_FILE_TAG, "section in", mwmValue.GetCountryFileName(), ":", e.Msg()));
  }
  return false;
}

bool ReadRoadPenaltyFromMwm(MwmValue const & mwmValue, VehicleType vehicleType, RoadPenalty & roadPenalty)
{
  try
  {
    auto const reader = mwmValue.m_cont.GetReader(ROAD_PENALTY_FILE_TAG);
    ReaderSource src(reader);

    // Read number of vehicle types
    uint32_t numVehicleTypes = ReadPrimitiveFromSource<uint32_t>(src);
    if (numVehicleTypes <= static_cast<uint32_t>(vehicleType)
        && vehicleType == VehicleType::Decoder
        && numVehicleTypes > static_cast<uint32_t>(VehicleType::Car))
        // This is expected for older mwm files (up to v11) - not an error
        vehicleType = VehicleType::Car;
    CHECK(numVehicleTypes > static_cast<uint32_t>(vehicleType), ());

    // Skip to the correct vehicle type
    for (uint32_t i = 0; i < static_cast<uint32_t>(vehicleType); ++i)
    {
      RoadPenalty dummy;
      RoadPenaltySerializer::Deserialize(src, dummy, static_cast<VehicleType>(i));
    }

    // Read the penalty data for this vehicle type
    RoadPenaltySerializer::Deserialize(src, roadPenalty, vehicleType);
    return true;
  }
  catch (Reader::OpenException const &)
  {
    // This is expected for older mwm files - not an error
    LOG(LINFO, (ROAD_PENALTY_FILE_TAG, "section not found in", mwmValue.GetCountryFileName(),
                "- using legacy penalty system"));
  }
  catch (Reader::Exception const & e)
  {
    LOG(LERROR,
        ("Error while reading", ROAD_PENALTY_FILE_TAG, "section in", mwmValue.GetCountryFileName(), ":", e.Msg()));
  }
  return false;
}

// static
unique_ptr<IndexGraphLoader> IndexGraphLoader::Create(VehicleType vehicleType, bool loadAltitudes,
                                                      shared_ptr<VehicleModelFactoryInterface> vehicleModelFactory,
                                                      shared_ptr<EdgeEstimator> estimator, MwmDataSource & dataSource,
                                                      RoutingOptions routingOptions, TimeGetterT timeGetter)
{
  return make_unique<IndexGraphLoaderImpl>(vehicleType, loadAltitudes, vehicleModelFactory, estimator, dataSource,
                                           routingOptions, std::move(timeGetter));
}

void DeserializeIndexGraph(MwmValue const & mwmValue, VehicleType vehicleType, IndexGraph & graph)
{
  FilesContainerR::TReader reader(mwmValue.m_cont.GetReader(ROUTING_FILE_TAG));
  ReaderSource<FilesContainerR::TReader> src(reader);

  IndexGraphSerializer::Deserialize(graph, src, GetVehicleMask(vehicleType));

  // Do not load restrictions (relation type = restriction) for pedestrian routing.
  // https://wiki.openstreetmap.org/wiki/Relation:restriction
  /// @todo OSM has 49 (April 2022) restriction:foot relations. We should use them someday,
  /// starting from generator and saving like access, according to the vehicleType.
  ASSERT(vehicleType != VehicleType::Transit, ());
  if (vehicleType != VehicleType::Pedestrian)
  {
    RestrictionLoader restrictionLoader(mwmValue, graph);
    if (restrictionLoader.HasRestrictions())
    {
      graph.SetRestrictions(restrictionLoader.StealRestrictions());
      graph.SetUTurnRestrictions(restrictionLoader.StealNoUTurnRestrictions());
    }
  }

  RoadAccess roadAccess;
  if (ReadRoadAccessFromMwm(mwmValue, vehicleType, roadAccess))
    graph.SetRoadAccess(std::move(roadAccess));

  RoadPenalty roadPenalty;
  if (ReadRoadPenaltyFromMwm(mwmValue, vehicleType, roadPenalty))
    graph.SetRoadPenalty(std::move(roadPenalty));
}

uint32_t DeserializeIndexGraphNumRoads(MwmValue const & mwmValue, VehicleType vehicleType)
{
  FilesContainerR::TReader reader(mwmValue.m_cont.GetReader(ROUTING_FILE_TAG));
  ReaderSource<FilesContainerR::TReader> src(reader);
  return IndexGraphSerializer::DeserializeNumRoads(src, GetVehicleMask(vehicleType));
}
}  // namespace routing
