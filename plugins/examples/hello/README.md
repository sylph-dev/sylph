# Hello Reference Plugin (`hello`)

Minimal, self-contained example demonstrating the Sylph Java Plugin API (`sylph.plugin.*`):

- **Tools exposed:**
  - `plugin_hello_ping` — returns `{pong, frame, title, slug, tainted, version}`.
  - `plugin_hello_wait_until` — runs an in-process `sylph_step` loop until a Sylph condition expression becomes true, respecting cancellation (`ctx.checkCancelled()`).
- **Web Workbench panels exposed:**
  - `hello.status` (HUD strip) — live frame counter & taint status.
  - `hello.symbols` (opt-in card) — table of live Knowledge Base symbol values.

## Build & Run

`plugins/examples/hello/` is not auto-loaded directly (Sylph loads top-level `plugins/*.jar` and `kb/<slug>/plugins/*.jar`). Copy it into `plugins/` (or a game's `kb/<slug>/plugins/`) and build it with either the CLI or a live tool call:

```bash
# 1. Build Sylph (produces build/sylph.jar and build/sylph-plugin-api.jar)
./build.sh

# 2. Copy the example into plugins/ and compile it to plugins/hello.jar
cp -r plugins/examples/hello plugins/hello
./sylph plugin build plugins/hello

# 3. Start Sylph (auto-loads plugins/hello.jar)
./sylph serve --web-port 9999

# 4. Call the plugin tool over HTTP
curl -s -X POST http://127.0.0.1:9999/api/tool \
  -H 'Content-Type: application/json' \
  -d '{"tool":"plugin_hello_ping","args":{}}'
```

Or hot-build and hot-reload inside a running Sylph session without restarting:

```json
{"tool": "sylph_plugin", "args": {"op": "build", "dir": "hello"}}
```

See [docs/12-plugins.md](../../../docs/12-plugins.md) for the complete `sylph.plugin` SPI reference.
