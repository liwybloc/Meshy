# Meshy

See [dual-platform setup](STONECUTTER.md) and [current validation and known issues](MIGRATION.md) before using these builds.

Meshy is a Minecraft optimization mod designed to reduce network bandwidth, client memory usage, and CPU overhead by replacing traditional chunk streaming with a hybrid mesh-based system.

## How It Works

Instead of sending complete chunk data for every visible chunk, Meshy streams two different representations:

- **Nearby chunks:** Full chunk data for collision, interaction, and normal gameplay.
- **Distant chunks** use server-generated geometry or a compact description of exposed solids from which the client rebuilds the same geometry.

Chunks dynamically transition between these representations as the player moves, preserving normal gameplay while reducing unnecessary data transmission and client-side processing.

## Goals

- Reduce server-to-client bandwidth.
- Reduce client CPU and RAM usage.
- Preserve full-resolution terrain rendering.
- Maintain seamless transitions between meshes and full chunks.
- Integrate with Sodium's rendering pipeline.
- Improve performance without sacrificing gameplay functionality.

## Development Status

Meshy is currently in active development. Performance, rendering accuracy, and mod compatibility are subject to change.

## Contributing

Contributions, bug reports, performance benchmarks, and compatibility improvements are welcome.

## License

Meshy is licensed under the **PolyForm Shield License 1.0.0** and is intended to remain free for both personal and commercial server use.

See [LICENSE](LICENSE) for complete terms.