package com.agent.lite.screen;

/**
 * Privileged screen perception, frame-stepped touch/key injection, and Android 13+ offscreen
 * VirtualDisplay management running as Android shell (UID 2000) or root (UID 0) inside a Shizuku UserService.
 * Never accepts arbitrary shell strings.
 */
interface IE2DeviceControl {
    void destroy() = 16777114;

    /** Dumps active window hierarchy on the specified displayId (0 = main display, >0 = virtual display) as JSON. */
    String dumpHierarchyJson(int displayId, long timeoutMillis) = 1;

    /** Captures main display scaled so longest edge <= maxEdge, encoded as JPEG bytes; writes physical [w, h] to physicalSize. */
    byte[] captureScreenJpeg(int maxEdge, int quality, out int[] physicalSize, long timeoutMillis) = 2;

    /** Executes one fixed primitive command (tap, swipe, pinch, global, keyboard/key, keyboard/input) on main display. */
    String command(String method, String paramsJson, long timeoutMillis) = 3;

    /** Opens or replaces an offscreen VirtualDisplay under leaseId (Android 13+); returns displayId > 0. */
    int openVirtualDisplay(long leaseId, int width, int height, int densityDpi, boolean allowSharedWake, long timeoutMillis) = 4;

    /** Closes and releases the VirtualDisplay owned by leaseId. */
    void closeVirtualDisplay(long leaseId) = 5;

    /** Executes one fixed primitive command routed directly to the VirtualDisplay owned by leaseId. */
    String virtualCommand(long leaseId, String method, String paramsJson, long timeoutMillis) = 6;

    /** Captures latest frame from VirtualDisplay owned by leaseId as scaled JPEG bytes. */
    byte[] captureVirtualJpeg(long leaseId, int maxEdge, int quality, out int[] physicalSize, out long[] metadata, long timeoutMillis) = 7;

    /** Launches an app package or component directly onto target displayId (0 = main, >0 = virtual display). */
    String launchOnDisplay(String packageOrComponent, int displayId, long timeoutMillis) = 8;

    /** Returns true while the VirtualDisplay owned by leaseId is still alive (not expired, replaced or closed). */
    boolean isLeaseActive(long leaseId) = 9;
}
