package com.github.kr328.clash.core.model

/**
 * Settings of one profile on their way into another. Exits are kept by name, and
 * a rule for a name the other profile lacks refuses its traffic, so each of those
 * needs a replacement first.
 *
 * What the other profile has set for other apps and sites stays.
 */
class RoutingCopy(private val from: RoutingSettings, private val to: RoutingState) {
    /** An exit the other profile lacks, and how many settings use it. */
    data class Missing(val name: String, val apps: Int, val sites: Int)

    fun missing(withSites: Boolean): List<Missing> {
        val apps = from.apps.values.map { it.target }.filter(to::isMissing).groupingBy { it.name }.eachCount()
        val sites = sitesOf(withSites).map { it.target }.filter(to::isMissing).groupingBy { it.name }.eachCount()

        return (apps.keys + sites.keys).sorted().map { Missing(it, apps[it] ?: 0, sites[it] ?: 0) }
    }

    /**
     * [replacements] are by the name of the missing exit; null leaves what used it
     * to the subscription. One without a replacement keeps its name.
     */
    fun patch(withSites: Boolean, replacements: Map<String, RouteTarget?>): RoutingPatch {
        fun replaced(target: RouteTarget): RouteTarget? =
            if (to.isMissing(target) && target.name in replacements) replacements[target.name] else target

        val sites = sitesOf(withSites).map { it to replaced(it.target) }

        return RoutingPatch(
            apps = from.apps.mapValues { (_, route) -> replaced(route.target)?.let { route.copy(target = it) } },
            removeSites = sites.filter { it.second == null }.map { it.first },
            putSites = sites.mapNotNull { (site, target) -> target?.let { site.copy(target = it) } },
        )
    }

    /** How many of the other profile's own app settings [patch] changes or takes away. */
    fun changedApps(patch: RoutingPatch): Int =
        to.settings.apps.count { (name, route) -> name in patch.apps && patch.apps[name] != route }

    /** The same for its website rules. */
    fun changedSites(patch: RoutingPatch): Int {
        val put = patch.putSites.associateBy { it.key }
        val removed = patch.removeSites.map { it.key }.toSet()

        return to.settings.sites.count { it.key in removed || put[it.key].let { new -> new != null && new != it } }
    }

    private fun sitesOf(withSites: Boolean) = if (withSites) from.sites else emptyList()
}
