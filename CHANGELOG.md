# Postcards 1.7.1
A server-side Minecraft mod for Fabric and plugin for Paper: players place virtual cameras with `/postcard set`, and every day the server renders what each camera sees and posts the picture to a Discord webhook.

## Changes
- While players are online, renders use spare cores. The CPU share starts at `renderCpuShare`, grows while the server keeps up, up to every core but one, and halves whenever a tick is slow or late. Six renders in the 2-core benchmark took 131 s instead of 179 s, and on 4 cores 85 s instead of 144 s, with 20 TPS throughout. Turn it off with `adaptiveCpuShare` if other servers share the host's CPU. See [Performance](https://github.com/kunaigear/mc-postcards/blob/main/docs/performance.md#players-online)
- Supports 26.3 and requires Java 25. Fabric: Fabric Loader 0.19.5 or newer, Fabric API and Polymer. Paper: tested on build 273. The client helper needs Fabric API only
