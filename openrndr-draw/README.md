# openrndr-draw

The drawing API of OPENRNDR: `Drawer`, color buffers, render targets, vertex buffers, shade styles and compute styles.
This module has no graphics backend of its own, drivers such as `openrndr-gl3` and `openrndr-vulkan` implement it.

This document explains two parts of the API for programs that do a lot of GPU work each frame:

- [`computePipeline`](#computepipeline) runs compute styles in stages
- [`drawPipeline`](#drawpipeline) records draws once and executes them each frame

Both are made once, outside of the draw loop, and executed as often as needed. They are available since 0.5.1.

## computePipeline

`ComputeStyle.execute()` runs one dispatch. When work consists of several dispatches, some of them need the results of
others and some don't. A compute pipeline makes that explicit:

- **stages** run one after the other, each sees everything the stages before it wrote
- **dispatches** within a stage must not depend on each other: none reads or writes what another one writes. They may
  run in any order and at the same time

The pipeline places the memory barriers. Work that comes after the pipeline sees all of its writes.

```kotlin
val count = 1024
val particles = vertexBuffer(vertexFormat(BufferAlignment.STD430) {
    attribute("offset", VertexElementType.VECTOR2_FLOAT32)
    attribute("velocity", VertexElementType.VECTOR2_FLOAT32)
}, count)
particles.put {
    repeat(count) {
        write(Vector2(Random.nextDouble(100.0), Random.nextDouble(100.0)))
        write(Vector2(Random.nextDouble(-10.0, 10.0), Random.nextDouble(-10.0, 10.0)))
    }
}

val move = computeStyle {
    workGroupSize = IntVector3(64, 1, 1)
    computeTransform = """
        uint i = gl_GlobalInvocationID.x;
        b_particles.vertex[i].offset += b_particles.vertex[i].velocity * p_dt;
    """.trimIndent()
    buffer("particles", particles.shaderStorageBufferView())
    parameter("dt", 0.0)
}

val bounce = computeStyle {
    workGroupSize = IntVector3(64, 1, 1)
    computeTransform = """
        uint i = gl_GlobalInvocationID.x;
        vec2 p = b_particles.vertex[i].offset;
        vec2 v = b_particles.vertex[i].velocity;
        b_particles.vertex[i].velocity = mix(v, -v, notEqual(p, clamp(p, 0.0, 100.0)));
        b_particles.vertex[i].offset = clamp(p, 0.0, 100.0);
    """.trimIndent()
    buffer("particles", particles.shaderStorageBufferView())
}

var dt = 1.0 / 60.0
val simulation = computePipeline {
    stage { dispatch(move, count / 64) { parameter("dt", dt) } }
    stage { dispatch(bounce, count / 64) }
}
```

Run it once, or several times in a row. Each time sees what the time before wrote:

```kotlin
simulation.execute()
simulation.execute(times = 4)
```

### Dispatches

`dispatch(style, width, height, depth)` takes the number of *work groups*, not the number of invocations. With a
`workGroupSize` of 64, 1024 particles need 16 work groups. A `ComputeShader` can be dispatched in place of a style.

### Parameters per dispatch

The block after `dispatch` sets parameters for that dispatch only, so one style can be used several times with other
values. The style keeps its own values.

- The block runs each time the pipeline is executed. In the example, a new value of `dt` is used from the next
  `execute()` on.
- The style must have the parameter, with the same type. Otherwise `execute()` throws an `IllegalArgumentException`.
- Only parameters can be set. Buffers and images are those bound to the style; to alternate between two buffers, use
  two styles.

## drawPipeline

Drawing with `Drawer` finds the shader, the state and the bindings of each draw again each frame. For scenes with many
draws that stay mostly the same, a draw pipeline records the draws once. What can change is set in blocks that run each
time the pipeline is executed.

A draw pipeline has **passes** that run one after the other. Each pass renders its **draws** into a render target.

```kotlin
val target = renderTarget(640, 480) {
    colorBuffer()
    depthBuffer()
}

val triangle = vertexBuffer(vertexFormat { position(3) }, 3)
triangle.put {
    write(Vector3(0.0, 0.0, 0.0))
    write(Vector3(2.0, 0.0, 0.0))
    write(Vector3(1.0, 2.0, 0.0))
}

val flat = shadeStyle {
    fragmentTransform = "x_fill = p_color;"
    parameter("color", ColorRGBa.WHITE)
}

val red = parameterGroup { parameter("color", ColorRGBa.RED) }
val positions = List(100) { Vector3((it % 10) * 10.0, (it / 10) * 10.0, 0.0) }

val scene = drawPipeline {
    pass(target) {
        clear(color = ColorRGBa.BLACK, depth = 1.0)
        state {
            depthWrite = true
            depthTestPass = DepthTestPass.LESS_OR_EQUAL
        }
        each {
            projection = ortho(0.0, 100.0, 0.0, 100.0, -1.0, 1.0)
        }
        for (position in positions) {
            draw(triangle, DrawPrimitive.TRIANGLES, style = flat, group = red) {
                model = transform { translate(position) }
            }
        }
    }
}
```

Execute it each frame. Afterwards the attachments of the target can be used as textures:

```kotlin
scene.execute()
drawer.image(target.colorBuffer(0))
```

`execute(drawer)` uses the view and projection of the drawer for passes that don't set their own. Without a drawer they
are the identity. The model matrix of the drawer is not used, a draw sets its own.

### What is recorded and what runs each time

| In a pass      | When                 | Use it for                                                                         |
|----------------|----------------------|------------------------------------------------------------------------------------|
| `clear(...)`   | recorded             | the color, depth and stencil the target is cleared to; what is left out is kept    |
| `state { }`    | recorded             | blending, depth test, culling, for the draws added after it                        |
| `draw(...)`    | recorded             | buffers, primitive, style, parameter group                                         |
| `each { }`     | each `execute()`     | `view`, `projection`, `enabled`, `drawOnly(...)` and parameters for the whole pass |
| block of `draw`| each `execute()`     | `model`, `enabled`, `instanceCount`, `first`, `count`, `cullTestPass`, `instanceAttributes` and parameters |

A pass that is not `enabled` is skipped completely: its target isn't cleared either.

Write buffers before `execute()`, not inside the blocks.

### Where parameter values come from

Values are taken in this order, later ones win:

1. the shade style
2. the `ParameterGroup` of the draw
3. the `each` block of the pass
4. the block of the draw

As in compute pipelines, the style must have each parameter with the same type.

Use a `ParameterGroup` for values that several draws share and that change rarely, such as a material. It can be changed
at any time, the next `execute()` uses the new values:

```kotlin
red.parameter("color", ColorRGBa.PINK)
```

### Drawing a selection

`draw` returns the index of the draw in its pass. `drawOnly` draws just the given indices, in that order. The blocks of
the other draws don't run, which makes it a good fit for culling on the CPU:

```kotlin
val visible = IntArray(positions.size)
var visibleCount = 0

val culled = drawPipeline {
    pass(target) {
        clear(color = ColorRGBa.BLACK, depth = 1.0)
        each {
            projection = ortho(0.0, 100.0, 0.0, 100.0, -1.0, 1.0)
            drawOnly(visible, visibleCount)
        }
        for (position in positions) {
            draw(triangle, DrawPrimitive.TRIANGLES, style = flat) { model = transform { translate(position) } }
        }
    }
}

visibleCount = 0
for (i in positions.indices) {
    if (positions[i].x < 50.0) visible[visibleCount++] = i
}
culled.execute()
```

### Instances

Pass `instanceAttributes` and an `instanceCount` to draw instances. This draws the particles of the compute example,
straight from the buffer the compute styles write:

```kotlin
val dots = shadeStyle {
    vertexTransform = "x_position.xy += i_offset;"
    fragmentTransform = "x_fill = vec4(1.0);"
}

val particlePass = drawPipeline {
    pass(target) {
        clear(color = ColorRGBa.BLACK, depth = 1.0)
        each { projection = ortho(0.0, 100.0, 0.0, 100.0, -1.0, 1.0) }
        draw(
            triangle, DrawPrimitive.TRIANGLES, style = dots,
            instanceAttributes = listOf(particles), instanceCount = count
        )
    }
}

simulation.execute()
particlePass.execute()
```

### Draws the GPU decides on

`drawCommands` draws the commands of a `CommandBuffer`. A compute style can write them, so the GPU decides what is
drawn without the CPU reading anything back. Each command draws one triangle here, and finds its particle through
`baseInstance`:

```kotlin
val commands = commandBuffer(count.toUInt())

val cull = computeStyle {
    workGroupSize = IntVector3(64, 1, 1)
    computeTransform = """
        uint i = gl_GlobalInvocationID.x;
        b_commands.commands[i].vertexCount = 3u;
        b_commands.commands[i].instanceCount = b_particles.vertex[i].offset.x < 50.0 ? 1u : 0u;
        b_commands.commands[i].baseVertex = 0;
        b_commands.commands[i].baseInstance = i;
    """.trimIndent()
    buffer("commands", commands)
    buffer("particles", particles.shaderStorageBufferView())
}

val cullPass = computePipeline { stage { dispatch(cull, count / 64) } }

val culledParticles = drawPipeline {
    pass(target) {
        clear(color = ColorRGBa.BLACK, depth = 1.0)
        each { projection = ortho(0.0, 100.0, 0.0, 100.0, -1.0, 1.0) }
        drawCommands(
            listOf(triangle), DrawPrimitive.TRIANGLES, commands,
            style = dots, instanceAttributes = listOf(particles)
        )
    }
}

cullPass.execute()
culledParticles.execute()
```

## Backends

The results are the same on all backends that support the features used, the gains differ:

|                   | OpenGL                                                                     | Vulkan                                                            |
|-------------------|----------------------------------------------------------------------------|-------------------------------------------------------------------|
| `computePipeline` | dispatches run one by one, with a barrier after each stage                 | barriers only between stages, dispatches in a stage may overlap   |
| `drawPipeline`    | shaders and uniforms are looked up once, values are written when they change | the same, and the bindings of draws are kept                      |

Other drivers run the dispatches and draws one by one. A driver does better by implementing `ComputePipelineExecutor`
or `DrawPipelineExecutor`.

Compute styles need OpenGL 4.3 or OpenGL ES 3.1. `drawCommands` needs OpenGL 4.3, or OpenGL ES 3.1 with
`GL_EXT_multi_draw_indirect`.
