Helix worker for Linux
======================

A Helix worker runs pipelines for Tray. It is Carte with the Tray plugin.
It needs Java 21 on the PATH (or JAVA_HOME / PENTAHO_JAVA_HOME set).

1. Unzip it, for example to /opt/helix-worker. The path may not have spaces, quotes, $, ` or \ in it.
2. In worker.properties, set tray.url to Tray's address.
3. Install the service as root:
     sudo ./install-service.sh
   It asks for the registration token (from the Tray administrator) and keeps it in work/tray.token,
   readable only by the helix-worker user. To give it in a file instead: --token-file FILE.
4. On Administration > Tray in the Helix Console the worker appears as Pending. Compare the key
   fingerprint with the one in logs/worker.log, and approve it.

The service runs as the helix-worker user, which has no login shell. The package belongs to root;
the worker writes only to work/ and logs/. It starts at boot, and starts again whenever it stops,
also after running out of memory: the Tray page then shows its runs as "the worker ran out of memory".

Other settings in worker.properties: worker.id, bind, port, advertised.url, slots, labels, heap.

Logging limits: the worker keeps a job's copy of its log under 4 MB, at most 50,000 log lines for 240
minutes, 500 job history entries, and forgets ended runs after 60 minutes. To change one, set it in
work/.kettle/kettle.properties (KETTLE_MAX_LOG_BUFFER_SIZE_MB, KETTLE_MAX_LOG_SIZE_IN_LINES,
KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES, KETTLE_MAX_JOB_TRACKER_SIZE, KETTLE_MAX_JOB_ENTRIES_LOGGED,
KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES); the worker's log lists the values in force at start.
Changes take effect on the next start:  sudo systemctl restart helix-worker
Remove the service:                     sudo ./uninstall-service.sh
Run it in a terminal instead:           ./worker.sh   (with the token in TRAY_TOKEN or tray.token.file)
