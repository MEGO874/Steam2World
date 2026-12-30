# Network test report

Minecraft Java 26.4, Java 25, Fabric Loader 0.20.1, required modules from Fabric API 0.169.4+26.4. Windows x64, bundled Steamworks 1.65, default AppID 480. The lab loaded Steam2World 0.1.1 from the release JAR on one Windows machine. All 29 paths matched their expected outcomes. Of these, 25 delivered the complete payload, three timed out while connecting and one timed out after connection.

## What ran

- **Steam client.** The packaged mod initialized the Steam SDK and obtained current authentication and relay status. A private lobby was created, tagged and rejoined by its owner. `ConnectP2P`, connection callbacks, `AcceptConnection` and reliable messages worked against the same Steam user. Steam marked this connection as local. No invitation was sent to another account.
- **Two game instances.** In separate Fabric clients the guest reached play, received a stack of three diamonds and rejoined the saved world with its previous UUID and inventory. The owner remained in the world. Separate runs covered error 5003 during play, access closed by the owner, and removal of an individual guest. Each run checked the reason shown on the vanilla disconnect screen. The game fixture uses the host's private Steam lobby and a self-connection, a one-use local pipe to the guest JVM and a synthetic second identity, membership and relay indication. These substitutions live in `src/qa` only.
- **Packet paths.** [All 29 runs](network.csv) used the Steamworks IP sockets API on 127.0.0.1. Each positive run exchanged the mod's HELLO and READY frames and compared 131,101 bytes in each direction after delivery through Netty and Steam reliable messages. Each payload used a different random seed. The Rust process forwarded only loopback UDP. It could independently enable an actual [BoringTun WireGuard](https://github.com/cloudflare/boringtun) tunnel on either leg and a stateful filter requiring an outbound relay association. NAT and firewall rules are lab models. The lab sends a datagram from an unrelated port through the filter before and after registration. No system routing or security settings were changed.

The transport test deliberately separates the Steam IP sockets path from the production P2P path. Only the latter requires authenticated, encrypted relay flags. The tests do not establish WAN performance, compatibility with specific commercial VPNs or Windows Firewall configurations, or availability of Valve SDR between two Steam accounts.

## VPN and filtering

Each cell is a separate run. Both VPN and filter columns use host first, guest second.

| WireGuard | Both filters off | Host only | Guest only | Both on |
|---|---|---|---|---|
| Neither | Pass | Pass | Pass | Pass |
| Host | Pass | Pass | Pass | Pass |
| Guest | Pass | Pass | Pass | Pass |
| Both | Pass | Pass | Pass | Pass |

The filter only allows replies from the registered relay. Outbound UDP can still be blocked independently. The VPN switch occurs in the test process and never changes the user's VPN.

## Faults and fixes

| Scenario | Observation |
|---|---|
| Port-restricted mapping, symmetric mapping, double translation | The lab used actual UDP source-port changes with an outbound registration on both sides. Delivery continued after replacing both mappings. |
| Loss, reordering, duplication | The relay dropped every 23rd packet, delayed every 7th and duplicated every 29th eligible packet. Both payloads arrived intact. |
| Jitter or short interruption | A 45–84 ms one-way delay and a separate 750 ms outage both recovered. |
| Route switch | The relay rotated both port mappings and changed both tunnel states during delivery. The local endpoint stayed stable. |
| Host or client outbound blocked, or closed path | Steam returned 5003 at connect time in each case. |
| Established path cut | Steam returned 5003 during the stream. The game reports a lost link and suggests rejoining. A fresh connection passed. |
| UDP payload above 1,252 bytes discarded | [Before the fix](mtu-before.csv) the transfer stalled for 16 s. Setting Steam `MTU_PacketSize` to 1,150 restored delivery. The message size remains 16 KiB. |

The lab uses 2.9 s and 3.2 s initial and established timeouts to bound fault tests. Timings are local test observations. For a missing route, check Steam connectivity and outbound UDP for both peers. Keep the firewall enabled. No forwarded inbound Minecraft port is needed.

## Reproduce

Follow the [build instructions](../BUILD.md) and sign in to Steam. The release JAR supplies the native library. Build the optional loopback helper with Rust and the Windows C++ build tools. The helper and all test sources stay outside the mod JAR.

```powershell
cargo test --locked --release --manifest-path qa/network/Cargo.toml
cargo build --locked --release --manifest-path qa/network/Cargo.toml
.\gradlew.bat selfTest
.\gradlew.bat packagedSmoke -PtestDial
.\gradlew.bat networkMatrix
```

`build/networkMatrix/network.csv` contains one row per case. For a short run add `"-Pcases=loss,flap,mtu"`. To reproduce the original failing MTU control use `-Pcases=mtu -PtestMtu=0`. That negative control is expected to return a failed Gradle task.

## Remaining field test

Two consenting Steam friends should use separate PCs, different internet connections, matching mods and a disposable save. In each available network profile, try an invite, load chunks, close and reopen access, rejoin, change one route and repeat. Keep normal endpoint protection in place. Test alternative firewall policies only on dedicated isolated machines. Record the versions, the connection stage and numeric Steam error from both logs. Remove account identifiers before sharing logs. Do not publish a world, profile registry, private lobby code or login token.
