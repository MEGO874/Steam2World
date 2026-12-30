# Steam2World

Invite a Steam friend into your Minecraft Java 26.4 world. Your PC hosts the game, so the save stays with you. You don't need a VPN or port forwarding.

## Setup

Both players need Windows x64, Java 25, Fabric Loader 0.20.1 and Fabric API 0.169.4+26.4. Sign in to separate Steam accounts and add each other as friends.

Put the [mod JAR](https://github.com/MEGO874/Steam2World/releases/tag/v0.1.0) and Fabric API in `mods`. The public JAR requires the [Steamworks 1.65 library and launch settings](docs/BUILD.md#using-the-public-jar-on-windows-x64). Private tests use Spacewar (AppID 480).

## Play together

1. The guest opens **Steam** on the title screen.
2. The host loads a world, chooses **Esc → Steam → Open world**, selects a friend and clicks **Invite**.
3. The guest accepts the invitation in Minecraft.

Offline Minecraft profiles work with multiplayer enabled. Use the same Steam account and player name to keep your inventory.

This preview passed [local tests](docs/testing/GAME.md) with two game clients. A [test across two Steam accounts](docs/testing/NETWORK.md) is still pending.

[MEGO](https://github.com/MEGO874) · [Report a problem](https://github.com/MEGO874/Steam2World/issues)

Steam2World is an unofficial Minecraft mod. Mojang and Microsoft have no affiliation with it and haven't approved it.
