# Postcards 1.8.1
A server-side Minecraft mod for Fabric and plugin for Paper: players place virtual cameras with `/postcard set`, and every day the server renders what each camera sees and posts the picture to a Discord webhook.

## Changes
- `randomScheduleOffset` now gives a random time of day on an empty server too. An empty server pauses and its in-game clock stops, so the random delay changed nothing and pictures could show night about eight times in a row. The mod now keeps the server awake from the scheduled time until the run starts, up to 20 minutes, if nobody has been online for an hour. See [Performance](https://github.com/kunaigear/mc-postcards/blob/main/docs/performance.md#how-a-render-works)
- The Fabric jars have new names: `postcards-fabric-<version>.jar` for the server and `postcards-fabric-client-helper-<version>.jar` for the client helper. Delete the old `postcards-<version>.jar` and `postcards-client-<version>.jar` when you update
- Supports 26.3 and requires Java 25. Fabric: Fabric Loader 0.19.5 or newer, Fabric API and Polymer. Paper: tested on build 273. The client helper needs Fabric API only
