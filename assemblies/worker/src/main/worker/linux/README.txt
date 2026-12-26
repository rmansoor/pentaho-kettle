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
Changes take effect on the next start:  sudo systemctl restart helix-worker
Remove the service:                     sudo ./uninstall-service.sh
Run it in a terminal instead:           ./worker.sh   (with the token in TRAY_TOKEN or tray.token.file)
