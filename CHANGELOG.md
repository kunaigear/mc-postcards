# Postcards 1.7.0
A server-side Minecraft mod for Fabric and plugin for Paper: players place virtual cameras with `/postcard set`, and every day the server renders what each camera sees and posts the picture to a Discord webhook.

## Changes
- Paper: Postcards runs on Paper servers as a plugin, `postcards-paper-<version>.jar`, with no other plugins needed. Pictures are the same as on Fabric, except that mobs stand still and textures come from Mojang's client jar, so resource packs don't show. See [Compatibility](https://github.com/kunaigear/mc-postcards/blob/main/docs/compatibility.md#paper)
- While nobody is online, renders run at full speed: they ignore `renderCpuShare`, don't pause for slow ticks, and shade on every core. Turn it off with `fullSpeedWhenEmpty` if other servers share the host's CPU
- Shading runs on several threads. `renderCpuShare` goes up to 64 cores instead of 1, and above 1 the shaders split their work across that many threads. On 4 cores, realistic shading at 1080p takes 1.1 s instead of 3.0 s
- Renders need less memory. A 4K realistic render held at most 0.87 GB instead of 1.33 GB, and 4K now runs in a 1.5 GB heap instead of the 4 GB recommended before. Pictures are the same except for single pixels on block edges
- Supports 26.3 and requires Java 25. Fabric: Fabric Loader 0.19.5 or newer, Fabric API and Polymer. Paper: tested on build 273. The client helper needs Fabric API only
