# Building and testing Steam2World

Use JDK 25 and the included Gradle 9.8.2 wrapper. Fabric Loom downloads the Minecraft 26.4 libraries, Fabric Loader 0.20.1 and Fabric API 0.169.4+26.4 on the first run. Build and run the Java checks without Steam or a native SDK.

```powershell
.\gradlew.bat clean build compileQaJava --warning-mode fail
```

The public file is `build/libs/steam2world-fabric-26.4-0.1.0.jar`. The `check` task runs `selfTest` and `verifyPublicJar`. It checks admission, cancellation, saved identities, flow control, callbacks, error mapping, artifact contents and language files. No native code or test entrypoints are included in this JAR.

## Using the public JAR on Windows x64

1. Put the mod and [Fabric API](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.169.4%2B26.4/) into `mods` in a separate Fabric 26.4 instance. Both players need matching versions. Back up the host's world first.
2. Use a copy of [Steamworks SDK 1.65](https://partner.steamgames.com/doc/sdk) that you are authorized to use. Copy `redistributable_bin/win64/steam_api64.dll` into the instance as `config/s2w/steam_api64.dll`. The mod checks SHA-256 against `e6d9bafb9a41e42fba7b21553db49f8719027af3f0deb23ff86cfc44d60e776d` before loading it. A custom location can be specified with `-Ds2w.steamApi=<absolute-path>`.
3. For a private [Spacewar](https://partner.steamgames.com/doc/sdk/api/example?l=english) test, set the JVM option `-Ds2w.spacewar=true` in that instance. Start Steam first. Your Steam status may show Spacewar until the game closes. The mod creates a temporary `steam_appid.txt` only for that test and refuses to overwrite a conflicting file.
4. For a Steamworks project with its own authorized AppID, launch in that Steam application context and pass `-Ds2w.appId=<your-id>` for verification. Keep `s2w.spacewar` off. This mode has not been field-tested. The property alone cannot grant access to the app or the relay network.

Steam calls go through JNA provided by the game. Java 25 may print a restricted native access warning. See [Oracle's native access documentation](https://docs.oracle.com/en/java/javase/25/core/restricted-methods.html) before changing launcher-wide settings.

## Local development only

Place the same SDK library at `local/steamworks/steam_api64.dll` in the repository or pass `"-PsteamDll=C:\path\to\steam_api64.dll"`. Start a signed-in Steam client to run the live smoke checks.

```powershell
.\gradlew.bat packagedSmoke -PpublicQa -PtestDial
.\gradlew.bat packagedSmoke -PtestDial
.\gradlew.bat distSpacewar
```

The first smoke test loads the public JAR with the library staged in the test instance. The second uses the private `spacewar-win64` JAR, which embeds the checked DLL and opts into AppID 480. The tests create a private lobby and connect only to the current Steam account. Use `-PabiOnly` instead of `-PtestDial` to check symbols and layouts without starting a Steam session.

`distSpacewar` produces a private Windows test kit in `dist` with [Russian instructions](INSTALL-RU.txt). Do not attach the private kit or DLL to a public release. The [Steamworks overview](https://partner.steamgames.com/doc/sdk/api?l=english) explains app initialization and development IDs. Valve describes eligibility for [Steam Datagram Relay](https://partner.steamgames.com/doc/features/multiplayer/steamdatagramrelay?l=english) separately.

## Further checks

- [In-game checks](testing/GAME.md) cover the two-client fixture, UI, saved inventory, disconnects and command permissions.
- [Network tests](testing/NETWORK.md) describe the optional Rust loopback lab and its limitations.
- [Review notes](testing/AUDIT.md) list the fixes and known constraints.
- [Minecraft codec probe](../research/README.md) describes the separate test without Steam.
