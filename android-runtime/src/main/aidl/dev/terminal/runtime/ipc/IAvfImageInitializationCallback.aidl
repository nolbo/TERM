package dev.terminal.runtime.ipc;

oneway interface IAvfImageInitializationCallback {
    void onProgress(String phase);
    /** Untranslated failure detail for the installation failure report, sent before onComplete. */
    void onFailureDetail(String detail);
    void onComplete(String error);
}
