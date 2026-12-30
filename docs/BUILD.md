# Building Steam2World

To play, [download the JAR](https://github.com/MEGO874/Steam2World/releases/download/v0.1.1/steam2world-fabric-26.4-0.1.1.jar) and put it in `mods`. The steps below are for building and testing the mod.

## Build

Use JDK 25 and the included Gradle wrapper. The first build needs network access. The Java checks run without a signed-in Steam client.

```powershell
.\gradlew.bat clean build compileQaJava --warning-mode fail
```

The output is `build/libs/steam2world-fabric-26.4-0.1.1.jar`. Run `.\gradlew.bat dist` to copy the checked file and the [Russian guide](INSTALL-RU.txt) into `dist`.

Fabric Loom nests the base, lifecycle, resource loader and screen modules from Fabric API 0.169.4+26.4. Fabric Loader resolves the [nested JARs](https://docs.fabricmc.net/develop/loom/options) alongside an existing Fabric API installation. The independent QA harness, Steam tests and network helper stay out of the release.

## Steam runtime

Gradle fetches one Win64 redistributable from a [pinned Steamworks SDK 1.65 mirror](https://github.com/rlabrecque/SteamworksSDK/tree/df2baabf574a738ef1ea90a7e89339107fc0a279/redistributable_bin/win64). An existing `local/steamworks/steam_api64.dll` or `-PsteamDll=<path>` can supply the same bytes for an offline build. The expected SHA-256 is `e6d9bafb9a41e42fba7b21553db49f8719027af3f0deb23ff86cfc44d60e776d`. Gradle checks the library before packaging and inside the release. The Win64 binary is distributed with the mod under [Valve's SDK license, section 1.1(b)](https://partner.steamgames.com/documentation/sdk_access_agreement/?l=english). See [NOTICE.txt](../NOTICE.txt) for third-party notices.

At the first use of the Steam menu the mod verifies the library, extracts it under `.s2w` in the instance and loads it through Minecraft's JNA. It reuses a valid cached file and repairs a damaged one from the JAR. Steam2World loads the bundled file without a runtime download. Java 25 may log a [native access warning](https://docs.oracle.com/en/java/javase/25/core/restricted-methods.html). No JVM flag is needed on the tested runtime.

This preview defaults to [Spacewar](https://partner.steamgames.com/doc/sdk/api/example?l=english) (480). The mod creates a temporary `steam_appid.txt` in the working directory during initialization. It preserves existing files and stops on a conflicting ID. Developers with an authorized Steam application can set `-Ds2w.appId=<id>` to check their existing launch context. This override cannot grant [relay access](https://partner.steamgames.com/doc/features/multiplayer/steamdatagramrelay?l=english).

## Verify the package

```powershell
.\gradlew.bat packagedSmoke -PabiOnly
.\gradlew.bat packagedSmoke -PtestDial
```

The first command checks DLL extraction, the exported functions and the SteamID layout on Windows x64. For the second, start Steam and sign in. It verifies AppID 480, a private lobby, relay readiness and a connection to the current account. It sends no invitations.

## Further checks

- [In-game checks](testing/GAME.md) cover the two-client fixture, UI, saved inventory, disconnects and command permissions.
- [Network tests](testing/NETWORK.md) describe the optional Rust loopback lab and its limitations.
- [Review notes](testing/AUDIT.md) list the fixes and known constraints.
- [Minecraft codec probe](../research/README.md) describes the separate test without Steam.
