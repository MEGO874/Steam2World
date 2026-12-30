package dev.mego.s2w.steam;

import com.sun.jna.Library;
import com.sun.jna.Pointer;

/** Steamworks 1.65 flat C ABI, Windows x64. A C++ bool is one byte, not a JNA BOOL. */
interface SteamApi extends Library {
    byte SteamAPI_IsSteamRunning();
    int SteamAPI_InitFlat(Pointer error);
    int SteamAPI_GetHSteamPipe();
    void SteamAPI_Shutdown();
    void SteamAPI_ManualDispatch_Init();
    void SteamAPI_ManualDispatch_RunFrame(int pipe);
    byte SteamAPI_ManualDispatch_GetNextCallback(int pipe, Pointer message);
    void SteamAPI_ManualDispatch_FreeLastCallback(int pipe);
    byte SteamAPI_ManualDispatch_GetAPICallResult(int pipe, long call, Pointer data, int size, int kind, Pointer failed);
    Pointer SteamAPI_SteamUser_v023();
    Pointer SteamAPI_SteamUtils_v011();
    Pointer SteamAPI_SteamFriends_v018();
    Pointer SteamAPI_SteamMatchmaking_v009();
    Pointer SteamAPI_SteamNetworkingSockets_SteamAPI_v013();
    Pointer SteamAPI_SteamNetworkingUtils_SteamAPI_v004();
    byte SteamAPI_ISteamUser_BLoggedOn(Pointer user);
    long SteamAPI_ISteamUser_GetSteamID(Pointer user);
    int SteamAPI_ISteamUtils_GetAppID(Pointer utils);
    int SteamAPI_ISteamFriends_GetFriendCount(Pointer friends, int flags);
    long SteamAPI_ISteamFriends_GetFriendByIndex(Pointer friends, int index, int flags);
    int SteamAPI_ISteamFriends_GetFriendRelationship(Pointer friends, long user);
    int SteamAPI_ISteamFriends_GetFriendPersonaState(Pointer friends, long user);
    String SteamAPI_ISteamFriends_GetFriendPersonaName(Pointer friends, long user);
    byte SteamAPI_ISteamFriends_GetFriendGamePlayed(Pointer friends, long user, Pointer data);
    long SteamAPI_ISteamMatchmaking_CreateLobby(Pointer mm, int privacy, int limit);
    long SteamAPI_ISteamMatchmaking_JoinLobby(Pointer mm, long lobby);
    void SteamAPI_ISteamMatchmaking_LeaveLobby(Pointer mm, long lobby);
    byte SteamAPI_ISteamMatchmaking_InviteUserToLobby(Pointer mm, long lobby, long user);
    long SteamAPI_ISteamMatchmaking_GetLobbyOwner(Pointer mm, long lobby);
    int SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(Pointer mm, long lobby);
    long SteamAPI_ISteamMatchmaking_GetLobbyMemberByIndex(Pointer mm, long lobby, int index);
    byte SteamAPI_ISteamMatchmaking_SetLobbyJoinable(Pointer mm, long lobby, byte open);
    byte SteamAPI_ISteamMatchmaking_RequestLobbyData(Pointer mm, long lobby);
    byte SteamAPI_ISteamMatchmaking_SetLobbyData(Pointer mm, long lobby, String key, String value);
    String SteamAPI_ISteamMatchmaking_GetLobbyData(Pointer mm, long lobby, String key);
    void SteamAPI_ISteamNetworkingUtils_InitRelayNetworkAccess(Pointer utils);
    int SteamAPI_ISteamNetworkingUtils_GetRelayNetworkStatus(Pointer utils, Pointer details);
    int SteamAPI_ISteamNetworkingSockets_InitAuthentication(Pointer sockets);
    int SteamAPI_ISteamNetworkingSockets_GetAuthenticationStatus(Pointer sockets, Pointer details);
    int SteamAPI_ISteamNetworkingSockets_CreateListenSocketP2P(Pointer sockets, int port, int count, Pointer options);
    int SteamAPI_ISteamNetworkingSockets_ConnectP2P(Pointer sockets, Pointer identity, int port, int count, Pointer options);
    int SteamAPI_ISteamNetworkingSockets_AcceptConnection(Pointer sockets, int handle);
    byte SteamAPI_ISteamNetworkingSockets_GetConnectionInfo(Pointer sockets, int handle, Pointer info);
    byte SteamAPI_ISteamNetworkingSockets_CloseConnection(Pointer sockets, int handle, int reason, String detail, byte linger);
    byte SteamAPI_ISteamNetworkingSockets_CloseListenSocket(Pointer sockets, int handle);
    int SteamAPI_ISteamNetworkingSockets_SendMessageToConnection(Pointer sockets, int handle, Pointer data, int size, int flags, Pointer number);
    int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(Pointer sockets, int handle, Pointer messages, int count);
    void SteamAPI_SteamNetworkingMessage_t_Release(Pointer message);
    void SteamAPI_SteamNetworkingIdentity_SetSteamID64(Pointer identity, long value);
    long SteamAPI_SteamNetworkingIdentity_GetSteamID64(Pointer identity);
}
