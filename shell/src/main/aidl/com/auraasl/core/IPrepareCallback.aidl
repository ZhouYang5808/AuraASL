package com.auraasl.core;

oneway interface IPrepareCallback {
    void onProgress(int percent, String message);
    void onDone(boolean ok, String message);
}
