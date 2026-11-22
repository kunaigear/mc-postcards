# Postcards 1.6.1
A server-side Minecraft Fabric mod: players place virtual cameras with `/postcard set`, and every day the server renders what each camera sees and posts the picture to a Discord webhook.

## Changes
- Realistic shader: clouds on clear days are low and flat instead of tall, narrow fins, which looked odd with a wide FOV. Cloudy skies keep their shapes and are a little less tall
- Realistic renders are faster. On 2 cores, a 4K picture takes about half as long as in 1.6.0 (the village: 117–120 s, now 61–67.5 s) and a 1080p one about a quarter less (41–42 s, now 30–33.5 s). At normal size the pictures look the same. Zoomed in, clouds reflected in water are smoother, and at 4K cloud edges and creases are a touch softer
- Drawing is 5–20% cheaper with `simple` or no shader, with identical pictures
- Distant terrain reads from disk about 3× faster, and 4K renders spend 12% less time in GC pauses
- Supports 26.3, requires Java 25, Fabric Loader 0.19.5 or newer, Fabric API and Polymer. The client helper needs Fabric API only
