# In-game checks for Fabric 26.4

The `src/qa` mod can open **only its own disposable worlds** under `build/qa`. It must be launched by the Gradle QA profile. Do not put the QA jar in a regular instance. The distribution contains neither this mod nor the Java or Rust network tests.

## Running the fixtures

Use a Windows x64 development machine with Java 25 and the Steam client online. Build the private Spacewar artifact first. Each command opens a game window, runs a check, writes a per-run success marker and exits. The task fails if the marker is missing, even if the JVM exits normally.

```powershell
.\gradlew.bat runClient -Ps2wQa=ui -PpackagedQa
.\gradlew.bat runClient -Ps2wQa=menu -PpackagedQa
```

Replace `-PpackagedQa` with `-PpublicQa` to test the release jar. The fixture then puts the verified library in the test instance's `config/s2w` folder. The public `ui` run first checks the message for an unconfigured install, opts in to Spacewar in that JVM and presses Retry.

The UI tests use vanilla widgets on the title, multiplayer, pause and Steam screens. Add `-PcompactQa` to repeat at 648×486 (GUI scale 2) instead of 960×540. Use `-PenglishQa` to switch the disposable profile from Russian to English. Screenshots go to `build/qa/<role>/screenshots`. The test-only mixin displays invented player names and a simulated invitation. No Steam invitations are sent.

The `ui` run checks the empty state, selection, lobby ID validation, invitation cancellation, resizing and back navigation. The `menu` run switches the access selector both ways, creates a real private lobby, checks the integrated server is ticking without a LAN listener, tests keyboard activation and canceling guest removal, then closes the lobby. The disposable profile marks the vanilla tutorial as complete to keep its hints out of the screenshots. The mod leaves the player's tutorial settings alone.

For the two-player fixture, run these commands in separate terminals under the project root. Start the host first, then the guest within two minutes. The game folders and harness jars are separate.

```powershell
.\gradlew.bat runClient -Ps2wQa=host -PpackagedQa
.\gradlew.bat runClient -Ps2wQa=guest -PpackagedQa
```

Repeat with the same save to verify the guest UUID and inventory after restarting both clients. Add `-PcommandsQa` to **both** commands for a separate world with commands enabled. Add `-PcutQa` to the guest command to inject an established-link timeout. Use `-PhostEnd=close` or `-PhostEnd=kick` on both processes to exercise host actions during play. The fixture relays the actual close code through its local pipe and checks the translation on the guest's vanilla disconnect screen. A kick must leave the lobby open. Both paths must leave only the owner on the server. Do not edit code or replace the mod jar while either process is running.

The guest is a Fabric development profile. Realms and profile-property requests can return HTTP 401 in this environment. The harness verifies play, inventory, command results and teardown explicitly. See the [network report](NETWORK.md) for the distinction between local Steam tests and a cross-account field test.

## Release checks

The clean-build run covered five host and guest pairs and four menu runs. The fixtures shared their own saves between the public and private variants. Guest permissions stayed at level 0. The public file tested was `steam2world-fabric-26.4-0.1.0.jar` with SHA-256 `9dc93ea3af2e88e3ac1a7a827fb795e1af21098c1a064587626e3e32b05d89bb`.

| Jar | Scenario | Result |
|---|---|---|
| Public | New save, commands off | Guest reached play and received the test items. Both games exited normally. |
| Private | Same save, forced timeout | UUID and items persisted. The guest saw the lost link message. |
| Public | Owner closed the lobby during play | The guest saw the host departure message. The server returned to one player. See the [fixture cleanup note](AUDIT.md). |
| Private | New save, commands on, host removed guest | The guest saw the removal message. The host remained in the open lobby. |
| Public | Reopened commands-on save | Inventory and guest identity persisted. The owner kept command access. |
| Public | Russian, compact, title and multiplayer | The unconfigured setup message, retry, invitations, code field, selection, resize and return passed. |
| Public | Russian, compact, pause | Lobby controls, keyboard selection and cancellation passed. |
| Private | English, title and multiplayer | Friend list, invitations, code field, selection, resize and return passed. |
| Private | English, pause | Access mode, private lobby, guest removal prompt and closure passed. |

## Owner and command permissions

The checks exercise the actual 26.4 integrated server, its player list and the player command source. The read-only command `time query gametime` requires the game master permission. The test observes its result callback. It never runs as the server console.

| World setting | Owner check | Operator check | Permission level | Time query | Guest |
|---|---|---|---|---|---|
| Commands off, no explicit OP | true | false | 0 | denied | denied |
| Commands off, temporary explicit OP | true | true | 4 | allowed until deop | denied |
| Commands on | true | true | 4 | allowed | denied |

`IntegratedServer.isSingleplayerOwner` compares names ignoring case. The owner also has to pass `PlayerList.isOp` for owner-level commands. The fixture verifies identity by UUID and name before publishing, while the guest is present and after closing. Only the QA fixture temporarily adds and removes an owner OP entry in the commands-off test world. The mod never edits the operator list or the save's command setting.
