# Steam2World 0.1.1 review

Scope covers the Fabric 26.4 client mod, its integrated server hooks and the single Windows x64 release JAR. The local evidence and the remaining two-account test are described in the [network report](NETWORK.md) and [in-game checks](GAME.md).

## Findings addressed

| Area | Failure mode | Change and check |
|---|---|---|
| UDP path | Tunneling reduced the usable packet size and reliable messages stalled. | Cap the SDK's UDP payload at 1,150 bytes. Keep 16 KiB reliable messages. Compare the negative control with the MTU row in the matrix. |
| Worker lifetime | An accepted command could be discarded on Steam shutdown, leaving an open host or a guest waiting. | Queue admission and shutdown share a lock. A deterministic test stops the worker while both starts are pending, then starts it again. |
| Peer cleanup | A failed lobby operation could interrupt channel, listener and world cleanup. Registration could finish after a kick. | Revoke admission first, cancel pending registration, clean each resource independently and retire the SDK on cleanup failure. Tests inject a failed seal and late registration. |
| Local Steam fixture | The test adapter once destroyed a listener before releasing the two ends of a self-connection. The SDK printed a native assertion despite successful game exits. | Release the paired handles once, before closing the listener. A repeat of the host-close scenario showed no native assertion. The production adapter already closed peers first. |
| Flow control | A worker drain between the queue size check and writability change could delay resumption. | Change Netty writability on its event loop and recheck after throttling. The test drains over 40 MiB concurrently without a final empty poll. |
| World identity | Stale registry snapshots could lose a new entry when reopening quickly. Duplicate keys in Java Properties silently replaced earlier entries. | Serialize read, validate and replace off the server thread. Test two instances, owner collisions, duplicate keys, IDs and names, malformed UUIDs and empty files. |
| Host permissions | Treating every user as a guest would change the owner's vanilla commands. | Restrict the level override to admitted guest UUIDs. Check the owner before, during and after play with commands both enabled and disabled. |
| Shared AppID | Unrelated lobbies, stale prompts and host migration can confuse the user. | Filter advertised worlds and known invite mismatches. Recheck ownership, metadata, friendship and membership. Dismiss only the prompt that was shown. Ignore unrelated connection handles and late lobby completions that do not belong to this mod. |
| Menus | Resizing the server list created duplicate buttons. Long notices could be clipped. | Reposition the existing button, wrap notices and expire action feedback. Test two widths, keyboard selection, cancellation and return navigation. |
| Packaging | Development classpaths can conceal missing dependencies. | Check the release archive, run production Fabric with one JAR in `mods`, require all four modules to resolve from that JAR, then repeat with Fabric API installed. |
| Native library | A damaged cache or another app's settings could prevent the first connection. | Pin the Win64 binary at build and load time. Reuse a verified file, repair a corrupt one and reject unexpected path types. Preserve a conflicting AppID file and test Retry. |

## Remaining constraints

- An online Steam client, the same Steam app and compatible game/mod versions are required. This build supports Windows x64 and the checked Steamworks 1.65 ABI. It requires an authenticated, encrypted, relayed route. A direct route cannot silently replace it.
- The Steam SDK and its manual callback dispatch are process-wide. Running other mods that initialize Steam in the same JVM is unverified.
- Vanilla Realms, LAN publication and dedicated servers keep their own login flows. Server-side plugins, signed chat enforcement and third-party modpacks may make their own assumptions about names, profiles or socket addresses.
- A lost route may recover while Steam still has a connection. After terminal failure, rejoin explicitly. There is no host migration or automatic save transfer.
- Do not share `s2w-players.properties` or a raw game log. Back up the complete save before testing. An AppID for release and authorization for public use of the network are separate from the local technical tests.
