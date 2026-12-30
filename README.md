# Steam2World

Invite a Steam friend into your Minecraft Java 26.4 world. Your PC hosts the game and keeps the save. You don't need to open ports or install a VPN.

## Install

Both players need Windows x64, Java 25 and Fabric Loader 0.20.1 for Minecraft 26.4.

1. Put [Steam2World 0.1.1](https://github.com/MEGO874/Steam2World/releases/download/v0.1.1/steam2world-fabric-26.4-0.1.1.jar) in `mods`. Replace any older Steam2World JAR.
2. Sign in to Steam on both PCs. Use separate accounts that are friends.
3. Launch Minecraft with multiplayer enabled.

The JAR includes the required Fabric API modules and Steam library. You can keep Fabric API if other mods need it. No launch options are required. Steam may show **Spacewar** because this preview uses test AppID 480.

## Play together

1. The guest clicks **Steam** on the title screen.
2. The host loads a world, opens **Esc → Steam → Open world**, selects a friend and clicks **Invite**.
3. The guest accepts the invitation in Minecraft.

Offline Minecraft profiles work. Keep the same Steam account and player name to retain your inventory.

[Two local clients](docs/testing/GAME.md) passed the world and reconnect tests. A [test across two Steam accounts](docs/testing/NETWORK.md#remaining-field-test) is still pending.

[Инструкция на русском](docs/INSTALL-RU.txt) · [Build from source](docs/BUILD.md) · [Report a problem](https://github.com/MEGO874/Steam2World/issues)

Steam2World is an unofficial mod by [MEGO](https://github.com/MEGO874). Mojang, Microsoft and Valve have no affiliation with it and haven't approved it.
