# Performance

[← Back to the README](../README.md)

Rendering a picture is real work: the server loads the area around the camera, builds 3D geometry for it and draws
it in software. Postcards does all of that in the background and gives way to the game whenever the server is
busy. Renders take longer on a small server, but players shouldn't notice them.

## How a render works

1. At each scheduled time, all cameras are queued and rendered one at a time.
2. For each camera, the mod works out which chunks it can actually see (its view cone, up to `renderDistance`),
   plus a one-chunk margin. It loads them with temporary chunk tickets, nearest first and a few at a time. The
   tickets aren't saved and don't tick entities. Missing terrain is generated as it would be for a player.
3. A background thread builds geometry for the visible chunk sections, draws the frame, applies
   the [shader](shader.md) and encodes the image.
4. The tickets are removed and the picture is uploaded. HTTP 429 and 5xx responses are retried, and Discord's
   `retry_after` is respected.

A dedicated server stops ticking after it's been empty for a while (`pause-when-empty-seconds`). The schedule runs
on a wall-clock timer, so it still fires on an empty, paused server, and the mod keeps the server awake until the
queue is done.

The in-game time also stands still on a paused server. If nobody plays, it only moves on by the length of each run,
so a daily run that takes a minute shows about eight nights in a row. With `randomScheduleOffset`, the mod keeps
the server awake from the scheduled time until the run starts, up to 20 minutes, so the time of day changes by that
much too. It does so only if the last player left at least an hour ago or nobody has joined since the server
started. Otherwise the server pauses as usual, since the players' own time online has already moved the time of
day.

## Staying out of the way

- **CPU budget:** a render uses at most its share of the CPU, in cores. The share starts at `renderCpuShare`
  (default 0.25, a quarter of one core) and [grows while the server keeps up](#players-online). It works in slices
  of a few milliseconds and sleeps in between, while building geometry, drawing and shading. Above 1, the shaders split their work across that many threads, rounded up and at most the host's cores, and the
  share is divided between them. Building geometry and drawing stay on one thread.
- **Backing off:** if a server tick takes longer than 25 ms, or starts more than 30 ms late (for example because of
  garbage collection or world generation), the render and the chunk loader pause for a second.
- **Gradual chunk loading:** new chunk requests are only made while the server keeps up. A saved chunk arrives within
  a tick or two, so while every chunk in flight is that quick, up to 8 are requested per tick and 16 at once. As soon
  as one takes longer, usually because it's being generated, it's 2 per tick and 4 at once, and so it is for the
  rest of a camera's chunks once the server has been busy three times while they load. While the server is busy,
  one chunk per second is still requested, so a permanently busy server finishes eventually.

### Players online

A fixed share has to be small enough for the worst moment of the day, so most of the time it leaves cores idle.
With `adaptiveCpuShare` on (the default), the share grows by a quarter of a core after every second in which the
server kept up and the render used most of its share. It stops one core short of the host's cores, which leaves
that core to the server thread, so on a 2-core host it stops at 1. Each time a tick is slow or late, the share
halves, never below `renderCpuShare`, and the render pauses for a second as usual. The share carries over from one
render to the next and starts again from `renderCpuShare` after a stretch at [full speed](#nobody-online). With
`fullSpeedWhenEmpty` off, it also grows on an empty server, which is how the benchmark measures it.

Building geometry and drawing run on one thread, so the share only grows past one core while the shaders run on
several threads and actually use it. A share that the render can't use doesn't grow into one that a later stage
would use without being tested.

In the [render benchmark](development.md#render-benchmark), with the JVM pinned to its cores with `taskset`, the six
renders took a quarter to two fifths less time than with 1.7.0, which had a fixed share, and the server kept 20 TPS
in every second:

| Cores | Share | Six renders | Hitches | Worst second | Longest tick | Largest share |
|---|---|---|---|---|---|---|
| 2 | fixed (1.7.0) | 179 s | 5 | 19 TPS | 147 ms | 0.25 |
| 2 | adaptive | 131 s | 2 | 20 TPS | 80 ms | 1 |
| 4 | fixed (1.7.0) | 144 s | 1 | 20 TPS | 43 ms | 0.25 |
| 4 | adaptive | 85 s | 1 | 20 TPS | 52 ms | 1.72 |

Garbage collection paused the server about as often and as long either way. The render threads used the same CPU
time and allocated the same amount; they just spent less of the render asleep. On 4 cores the share stayed below 2:
shading takes only one to three seconds per render, too short to grow much further.

Like `fullSpeedWhenEmpty`, this only sees this server's ticks. If other servers share the host's CPU, set
`adaptiveCpuShare` to `false` and pick a fixed `renderCpuShare`.

### Nobody online

The CPU budget and backing off are there to protect players. While nobody is online and `fullSpeedWhenEmpty` is on
(the default), building geometry, drawing and shading don't sleep or pause for slow ticks, and the shaders split their
work across every core. Loading chunks and reading distant terrain still back off as usual: they share the server's
chunk loading and disk access, so pushing harder while it's behind doesn't make them finish sooner. The check runs
every tick, so a player who joins mid-render gets the throttled render within a tick.

The mod can only see its own players. If other servers or services share the host's CPU, set `fullSpeedWhenEmpty`
to `false`.

## Measurements

The first table comes from an earlier build with a fixed `renderCpuShare`. The other sections were measured with
the current defaults, so their share [grows while the server keeps up](#players-online).

These come from an emulated small host: 2 CPU cores, 3 GB heap and 200 mobs in force-loaded chunks. Each test
rendered one camera over already-generated terrain and one over new terrain. A hitch is a tick that started more
than 100 ms after the one before it (two ticks' worth), which players can notice.

| | Hitches | Worst second | Longest GC pause |
|---|---|---|---|
| Idle server | 4 per minute | 19 TPS | – |
| Without throttling | 42 per minute | 6 TPS | 122 ms |
| With throttling, 720p PNG | 6–7 per minute | 17–19 TPS | 42–75 ms |
| **With throttling, 1080p JPEG (default)** | **5 per minute** | **19–20 TPS** | **61 ms** |
| Same, plus Lithium, C2ME, ScalableLux and others | 8 per minute | 18–20 TPS | 75 ms |

- Both throttled rows were measured with the shader on. The hitch difference between them is within run-to-run
  noise.
- The remaining hitches mostly come from generating new terrain. That only happens the first time a camera renders
  an area, and it costs the same as a player exploring it. On later days the chunks load from disk.
- Renders finish faster with more cores, a higher `renderCpuShare`, or C2ME (which loads and generates chunks
  faster). How long they take today is in the next two sections.
- Each render logs how long it spent building, drawing and shading, and how long it waited for the server.

### Shaders

These come from the [render benchmark](development.md#render-benchmark) on 2 cores, two rounds, rendering the village
and peaks cameras from [the documentation pictures](development.md#documentation-pictures) next to 200 cows. The
time runs from queueing the render until the picture was saved. The renders without a shader read the distant terrain
from disk; the other two find it in the [distant terrain cache](distant-terrain.md#cache):

| Shader | Village | Peaks | Of that, shading and encoding |
|---|---|---|---|
| `none` | 13–17.5 s | 12–13 s | 0.5–1.5 s |
| `simple` | 11.5–12.5 s | 8 s | 0.5–1 s |
| `realistic` | 13.5–19 s | 9.5–12 s | 2.5–5.5 s |

Loading the chunks in view takes 4–5.5 s, building their geometry 1–5.5 s, drawing the frame 1.5–4.5 s, and reading
the distant terrain 1–3.5 s from disk or up to 1.5 s from the cache. The first round runs while the JIT is still
compiling, so it's the slower of the two. There were at most two hitches per render, and every second had 20 TPS. The
idle server had no hitches.

### Weaker hosts

These come from the [render benchmark](development.md#render-benchmark) on a 6-core desktop. It renders the village
and peaks cameras with each shader, six renders in all, next to 200 cows. The idle server had no hitches in any of
these setups. A core count only tells the JVM how many cores to plan for, with `-XX:ActiveProcessorCount`. A quota
takes CPU time away through a cgroup, the way a small VPS or a container limit does.

| Limits | Collector | Six renders | Hitches | Worst second | Longest tick | Longest GC pause |
|---|---|---|---|---|---|---|
| 4 cores | G1 | 63 s | 1 | 20 TPS | 42 ms | 77 ms |
| 2 cores (two runs) | G1 | 84–85 s | 0 | 20 TPS | 61–84 ms | 55–78 ms |
| 2 cores, 2 GB heap | G1 | 80 s | 1 | 20 TPS | 54 ms | 97 ms |
| 1 core (two runs) | Serial | 156–168 s | 0–1 | 20 TPS | 37–67 ms | 58–59 ms |
| Quota of 2 cores | G1 | 81 s | 2 | 20 TPS | 44 ms | 66 ms |
| Quota of 1 core (two runs) | Serial | 197–212 s | 2–3 | 18–19 TPS | 96–105 ms | 60–446 ms |
| Quota of half a core (two runs) | Serial | 392–411 s | 14–25 | 10–15 TPS | 104–213 ms | 892–907 ms |

- With two cores or more, the renders take about half as long as with one. The share grows up to every core but
  one, so on 2 cores the render gets a whole core instead of a quarter. With one core there is none to spare, and the
  share stays at `renderCpuShare`. With half a core, that share is half of all the CPU there is.
- The worst hitches come from garbage collection. The render threads allocate about 240 MB for every second of CPU
  time they get, and the throttle only counts CPU time. With one CPU the JVM picks the Serial collector, which stops
  the server for every collection. Young collections took up to 60 ms with one core and 90–110 ms under a quota.
  Under a quota, the JVM also ran one full collection when its code cache filled up, around the fifth render: 0.45 s
  in one of the two runs with one core, and 0.9 s in both with half a core. That accounts for the worst seconds.
- A real quota hurts more than fewer cores. The collector's threads, the render thread and the server share one
  budget per 100 ms. When it runs out, every thread waits for the next period, even in the middle of a tick.

## Render distance

`renderDistance` is in chunks, like Minecraft's own setting. The default of 16 (256 blocks) shows the landscape
around a scene instead of a wall of fog:

![6 chunks vs 16 chunks](images/render-distance.jpg)

Most of a render's time goes into building geometry for the chunks in view and drawing it, so the cost grows with
`renderDistance`. Values up to 32 are accepted, but expect roughly 4× the work of 16.

## Resolution

`width` and `height` go up to 7680×4320 (8K). The default is 1920×1080. At the same aspect ratio, loading chunks,
building geometry and reading distant terrain cost the same at any size. Drawing the frame and most of the shading
grow with the number of pixels, and `ssaa: 2` draws twice the width and height internally. The realistic shader's
clouds and ambient occlusion don't: bigger pictures work them out in bigger cells, as many as at 1080p.

Time per render in two runs of the [render benchmark](development.md#render-benchmark), on 2 cores with a 3 GB heap
and two rounds each: one at the default 1920×1080, one at 4K with `-PbenchWidth=3840 -PbenchHeight=2160`.

| Shader | Village 1080p | Village 4K | Peaks 1080p | Peaks 4K |
|---|---|---|---|---|
| `none` | 13–17.5 s | 12–22 s | 12–13 s | 14–17 s |
| `simple` | 11.5–12.5 s | 12.5–16.5 s | 8 s | 14.5–16.5 s |
| `realistic` | 13.5–19 s | 22.5–23 s | 9.5–12 s | 16.5–17 s |

- All twelve renders took 204 s at 4K against 149 s at 1080p, and 112 s of render-thread CPU against 50 s. Drawing
  went from 29 s to 56 s and shading from 23 s to 61 s. At 4K, 8 ticks in the twelve renders were hitches, the
  longest 185 ms, and every second had 20 TPS.
- **Memory:** a render holds the most while it draws the frame. In later runs on 4 cores, with a full collection every
  2 s to see what was still in use, the benchmark server held at most 550 MB with the realistic shader at 1080p and
  870 MB at 4K, against 160 MB idle. Without a shader it was 420 MB and 640 MB. At 4K the six renders ran in a 1.5 GB
  heap without a full collection, and the longest pause during a render was 59 ms. In 1.25 GB they needed two, of up
  to 0.21 s. Give a server that renders 4K at least 1.5 GB of heap.
- **Picture size:** a 4K JPEG was 2–3.8 MB, against 0.5–1.1 MB at 1080p, well within Discord's 10 MB limit.

8K is for big servers. Measured on an earlier build with a fixed `renderCpuShare` of 0.25, which also drew and shaded
about a tenth slower: one round at 7680×4320 with a 14 GB heap took 104–118 s per render without a shader or with
`simple`, and 191–244 s with `realistic`: 877 s for the six, about 3× a round at 4K on that build. The heap peaked at 7.7 GB, and the
longest garbage collection paused the server for 0.3 s. The JPEGs were 5.8–7.8 MB, close to Discord's limit, so a
busier scene may be sent at lower quality.
