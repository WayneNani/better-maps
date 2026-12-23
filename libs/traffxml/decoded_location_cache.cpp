#include "traffxml/decoded_location_cache.hpp"

#include "geometry/mercator.hpp"

#include <type_traits>

namespace traffxml
{
namespace
{
template <typename T>
void Append(std::string & key, T const & value)
{
  static_assert(std::is_trivially_copyable_v<T>);
  key.append(reinterpret_cast<char const *>(&value), sizeof(value));
}

template <typename T>
void AppendOptional(std::string & key, std::optional<T> const & value)
{
  Append(key, value.has_value());
  if (value)
    Append(key, *value);
}
}  // namespace

size_t DecodedLocationCache::Item::GetSegmentsCount() const
{
  size_t count = 0;
  for (auto const & [mwmId, segments] : m_decoded)
    count += segments.size();
  return count;
}

// static
std::string DecodedLocationCache::MakeKey(TraffLocation const & location, TrafficImpact const & impact)
{
  std::string key;
  for (auto const * point : {&location.m_from, &location.m_at, &location.m_via, &location.m_to})
  {
    Append(key, point->has_value());
    if (*point)
    {
      Append(key, (*point)->m_coordinates.m_lat);
      Append(key, (*point)->m_coordinates.m_lon);
    }
  }
  Append(key, location.m_directionality);
  AppendOptional(key, location.m_fuzziness);
  Append(key, location.m_ramps);
  AppendOptional(key, location.m_roadClass);
  // The decoder does not look at the name itself.
  Append(key, location.m_roadName.has_value());
  Append(key, impact.m_speedGroup == traffic::SpeedGroup::TempBlock);
  Append(key, location.m_roadRef.has_value());
  key += location.m_roadRef.value_or("");
  return key;
}

std::optional<DecodedLocationCache::Entry> DecodedLocationCache::Find(TraffLocation const & location,
                                                                      TrafficImpact const & impact)
{
  auto const it = m_index.find(MakeKey(location, impact));
  if (it == m_index.end())
    return {};

  Entry entry;
  entry.m_impact = it->second->m_impact;
  for (auto const & [mwmId, segments] : it->second->m_decoded)
  {
    // Also if it is still in use elsewhere, but about to be closed.
    if (!mwmId.GetInfo()->IsUpToDate())
    {
      Remove(it->second);
      return {};
    }
    entry.m_decoded[mwmId].insert(segments.begin(), segments.end());
  }
  m_items.splice(m_items.begin(), m_items, it->second);
  return entry;
}

void DecodedLocationCache::Put(TraffLocation const & location, TrafficImpact const & impact,
                               GlobalSimpleColoring const & decoded)
{
  auto key = MakeKey(location, impact);
  if (auto const it = m_index.find(key); it != m_index.end())
    Remove(it->second);

  Item item;
  item.m_key = key;
  item.m_impact = impact;
  for (auto const * point : {&location.m_from, &location.m_at, &location.m_via, &location.m_to})
    if (*point)
      item.m_rect.Add(mercator::FromLatLon((*point)->m_coordinates));
  for (auto const & [mwmId, segments] : decoded)
    item.m_decoded.emplace_back(mwmId, Segments(segments.begin(), segments.end()));

  m_segments += item.GetSegmentsCount();
  m_items.push_front(std::move(item));
  m_index.emplace(std::move(key), m_items.begin());

  while (m_items.size() > m_maxLocations || m_segments > m_maxSegments)
    Remove(std::prev(m_items.end()));
}

void DecodedLocationCache::OnMapRegistered(MwmSet::MwmId const & mwmId)
{
  auto const & info = *mwmId.GetInfo();
  for (auto it = m_items.begin(); it != m_items.end();)
  {
    auto const current = it++;
    bool isAffected = current->m_rect.IsIntersect(info.m_bordersRect);
    for (auto const & [decodedMwmId, segments] : current->m_decoded)
      isAffected |= decodedMwmId.GetInfo()->GetCountryName() == info.GetCountryName();
    if (isAffected)
      Remove(current);
  }
}

void DecodedLocationCache::Remove(Items::iterator it)
{
  m_segments -= it->GetSegmentsCount();
  m_index.erase(it->m_key);
  m_items.erase(it);
}
}  // namespace traffxml
