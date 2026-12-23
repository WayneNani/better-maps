#pragma once

#include "ev_planning/energy_model.hpp"

#include "routing/route.hpp"
#include "routing/segment.hpp"

#include "indexer/mwm_set.hpp"

#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

class DataSource;

namespace feature
{
class AltitudeLoaderCached;
}

namespace ev
{
// Altitudes of route segments from the map data, for routes built without altitudes (the car router does not load
// them). Loads each feature once.
class SegmentAltitudes
{
public:
  using MwmIdGetter = std::function<MwmSet::MwmId(routing::NumMwmId)>;

  SegmentAltitudes(DataSource const & dataSource, MwmIdGetter mwmIdGetter);
  ~SegmentAltitudes();

  // Altitude of the end of |segment| in meters, kUnknownAltitude if unknown.
  double GetEndAltitudeM(routing::Segment const & segment);

private:
  struct Mwm;
  Mwm * GetMwm(routing::NumMwmId numMwmId);

  DataSource const & m_dataSource;
  MwmIdGetter m_mwmIdGetter;
  std::map<routing::NumMwmId, std::unique_ptr<Mwm>> m_mwms;
};

// Keeps the altitudes of the last route: reading them from the maps takes long on a long route, and the next route is
// mostly similar (e.g. the same one with charging stops). Thread-safe.
class RouteAltitudesCache
{
public:
  using Loader = std::function<double(routing::Segment const & segment)>;

  // Altitudes of the ends of |segments|, in their order. Calls |load| only for segments which were not part of the
  // last route, or whose map (see |getMwmId|) was replaced since.
  std::vector<double> Get(std::vector<routing::RouteSegment> const & segments,
                          SegmentAltitudes::MwmIdGetter const & getMwmId, Loader const & load);

private:
  struct Route
  {
    std::map<routing::NumMwmId, MwmSet::MwmId> m_mwmIds;
    std::unordered_map<routing::Segment, double> m_altitudes;
  };

  std::mutex m_mutex;
  std::shared_ptr<Route const> m_lastRoute;
};

// Altitude of the end of a segment, kUnknownAltitude if unknown.
using AltitudeGetter = std::function<double(routing::RouteSegment const & segment)>;

// Altitude of the junction of the segment, e.g. for routes built with altitudes.
double GetJunctionAltitudeM(routing::RouteSegment const & segment);

// Route points for the energy model from the segments of a route. |startPoint| is the start of the first segment.
// Distances and times are relative to the first segment's start.
std::vector<RoutePoint> MakeRoutePoints(std::vector<routing::RouteSegment> const & segments,
                                        AltitudeGetter const & getAltitude);
// The same with the altitude of each segment, see RouteAltitudesCache.
std::vector<RoutePoint> MakeRoutePoints(std::vector<routing::RouteSegment> const & segments,
                                        std::vector<double> const & altitudesM);

RoadKind GetRoadKind(ftypes::HighwayClass highwayClass);
}  // namespace ev
