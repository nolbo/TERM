package dev.terminal.runtime.ipc;

/**
 * Invalidation only: the runtime reports which state topics changed and the client reads the
 * authoritative snapshot (getEnvironmentsJson, getEnvironmentSoftwareJson,
 * getEnvironmentBackupsJson) off its main thread. Registration delivers the registered topics
 * once. Notifications are coalesced and throttled by the runtime.
 */
oneway interface IRuntimeChangeListener {
    /** Environment list, runtime state, busy flags, linked profiles and sessions. */
    const int TOPIC_ENVIRONMENTS = 1;
    /** Software installation, repair, removal and install progress of an Environment. */
    const int TOPIC_ENVIRONMENT_SOFTWARE = 2;
    /** Backup, inspection and restore job snapshots. */
    const int TOPIC_BACKUP_JOBS = 4;
    /** The registration overflowed and was dropped: register again and refresh every topic. */
    const int RESYNC_REQUIRED = 0x40000000;

    void onStateChanged(int topics);
}
