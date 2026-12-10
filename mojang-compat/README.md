# Version-specific Minecraft calls in Mojang names

Small classes whose Minecraft calls changed between versions, written against Mojang's
names. The builds that use Mojang names (the NeoForge mod, the Forge mods for 1.14.4 and
later, and the Fabric mod for Minecraft 26.1 and later) compile exactly one
`<feature>-<variant>` folder per feature, chosen by Minecraft version in their
`build.gradle`. The Fabric mod for earlier versions uses Yarn names and has its own copies
in `fabric-mod/src/compat`. More: [docs/mod-architecture.md](../docs/mod-architecture.md#loaders).
