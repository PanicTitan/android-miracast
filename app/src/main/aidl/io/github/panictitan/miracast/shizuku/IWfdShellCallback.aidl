package io.github.panictitan.miracast.shizuku;

oneway interface IWfdShellCallback {
    void onLog(String level, String message);
    void onP2pStateChanged(String stateJson);
    void onPeerConnected(String peerIp, String peerMac, String deviceName, int controlPort, boolean isGroupOwner);
}

