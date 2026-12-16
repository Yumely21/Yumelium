# Yumelium

**Sodium + Iris + Nvidium + Lithium for Minecraft 1.12.2 (Cleanroom), in a single mod.**

Yumelium is a rendering and performance overhaul for Minecraft 1.12.2 running on
[Cleanroom](https://github.com/CleanroomMC/Cleanroom). It ports the modern CaffeineMC stack — normally exclusive to
1.16+ — back to 1.12.2:
This mod can generally be downloaded from GitHub or Modparks.(https://modparks.pitan76.net/)

- **Sodium terrain engine** (based on Embeddium 0.5.8 / Sodium 0.5.8): meshed chunk rendering, occlusion culling,
  translucency sorting, and the full correctness layer for 1.12.2 (`getActualState` connected blocks, metadata
  block families, biome color blending).
- **Iris-style shader pipeline**: runs OptiFine/Iris shader packs — developed and verified against
  **Complementary Unbound + Euphoria Patches** (r5.8.1 originally, r5.10.1 + Euphoria Patches 1.11.7 today) —
  with colored lighting (voxel flood-fill), world-space reflections, colored/entity/block-entity shadows,
  volumetric light, TAA, and per-dimension pipelines (Overworld / Nether / End). Visual parity is measured
  against real Iris 1.7.6 on 1.20.1.
- **Nvidium-style mesh-shader terrain** (NVIDIA GPUs): GPU-resident geometry with bindless mesh-shader
  rasterization, including full within-section translucency sorting. Suspended automatically while shaders are on.
- **Selective Lithium port**: the optimizations that actually help 1.12.2 (collision sweep, entity data tracker,
  pathfinding cache, sine LUT, explosion sweep) — each verified bit-identical to vanilla+Forge behaviour.
- **Yumelium Plus**: sky/fog/weather toggles, zoom, Nvidium settings, and an extended F3 debug screen (renderer,
  shadow pass, culling, Nvidium stats).

## Requirements

- Minecraft **1.12.2** on **Cleanroom** — built and tested against **0.7.19-alpha** (regular Forge is not supported)
- **Java 25 or newer** — Cleanroom 0.7.19-alpha and this jar are compiled for Java 25. The author runs it on Java 27
  and recommends a current Java release with JVM arguments that suit it (see [Java setup](#java-setup))
- **[Fugue](https://github.com/CleanroomMC/Fugue)** and **[Scalar](https://github.com/CleanroomMC/Scalar)** are
  recommended. Yumelium does not depend on them, but Cleanroom strongly recommends both: without them it warns that
  the pack may crash and, with its loading screen enabled, waits at that warning for a key press (for up to five
  minutes)
- Shader packs are **not** bundled — download e.g.
  [Complementary Shaders](https://www.complementary.dev/) separately and drop it into `shaderpacks/`
- The Nvidium path additionally needs an NVIDIA GPU with `GL_NV_mesh_shader`

### Java setup

Yumelium runs on Java 25; the author recommends a current Java release and uses these JVM arguments on Java 27:

```
-XX:+UseZGC -XX:+AlwaysPreTouch --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow --enable-final-field-mutation=ALL-UNNAMED -XX:+UseStringDeduplication -XX:+PerfDisableSharedMem
```

- `--enable-final-field-mutation` does not exist on Java 25, which will not start with it — leave that one argument
  out there.
- `-XX:+AlwaysPreTouch` makes the JVM touch its whole initial heap (`-Xms`) at start-up, so keep `-Xms` at a size the
  machine can spare.
- Cleanroom 0.7.19-alpha's launcher profile declares Java 25 only. To run a newer Java in Prism Launcher, turn on the
  option that skips the Java compatibility check.

## Building

```
./gradlew build
```

The jars land in `build/libs/`: `yumelium-<version>.jar` is the one to install; the `-mcp` jar (MCP names) is a
development artifact. The build needs JDK 25 and uses
[CleanroomGradle](https://github.com/CleanroomMC/CleanroomGradle); the project layout comes from the
[CleanroomModTemplate](https://github.com/CleanroomMC/CleanroomModTemplate).

## License

**LGPL-3.0** — see [LICENSE](LICENSE). Yumelium contains code derived from Sodium, Embeddium, Vintagium and
Lithium (all LGPL-3.0). See [CREDITS.md](CREDITS.md) for full attributions and third-party notices.

---

## 日本語

Yumelium は Cleanroom 上の Minecraft 1.12.2 向けに、Sodium(Embeddium 0.5.8 ベース)の地形描画エンジン、
Iris 互換のシェーダーパイプライン(Complementary Unbound で開発・検証)、Nvidium 方式のメッシュシェーダー描画、
Lithium の選別移植をひとつにまとめた描画・軽量化 MOD です。

- 前提: Cleanroom 0.7.19-alpha(このバージョンでビルド・動作確認) / Java 25 以上
- 作者は Java 27 で動かしており、新しい Java をそれに合った起動引数で使うことを推奨しています。使っている引数は、上の
  [Java setup](#java-setup) にあります。`--enable-final-field-mutation` は Java 25 には無い引数なので、Java 25 では外します。
  Cleanroom 0.7.19-alpha の起動構成が対応を宣言しているのは Java 25 だけなので、Prism Launcher でそれより新しい Java を
  使うには、Java の互換性チェックを無効にする必要があります
- [Fugue](https://github.com/CleanroomMC/Fugue) と [Scalar](https://github.com/CleanroomMC/Scalar) の導入を推奨します。
  Yumelium はこの 2 つに依存していませんが、Cleanroom が強く推奨しています。入っていないと、Cleanroom が「クラッシュする
  可能性がある」という警告を出し、読み込み画面が有効な場合はキーを押すまで(最長 5 分)そこで止まります
- シェーダーパックは同梱していません。Complementary 等を各公式サイトから入手して `shaderpacks/` に入れてください
- ライセンスは LGPL-3.0、帰属表示は [CREDITS.md](CREDITS.md) を参照
