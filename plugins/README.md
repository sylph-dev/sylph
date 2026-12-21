# Sylph plugins

Drop plugin **jars** here (global) or in `kb/<game-slug>/plugins/` (per game). Running servers load every top-level `*.jar` at startup (`--no-plugins` disables loading), and the `sylph_plugin` tool hot-loads them while a server runs.

`examples/hello/` is a reference plugin source tree. It is not auto-loaded, because only top-level jars are. To try it:

```bash
cp -r plugins/examples/hello plugins/hello
./sylph plugin build plugins/hello        # -> plugins/hello.jar
# or, against a running server:  {"tool":"sylph_plugin","args":{"op":"build","dir":"hello"}}
```

Full guide: [../AGENTS.md](../AGENTS.md) (section **Plugins**) and [../docs/12-plugins.md](../docs/12-plugins.md).
