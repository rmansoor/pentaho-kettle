Helix worker for Windows
========================

A Helix worker runs pipelines for Tray. It is Carte with the Tray plugin.
It needs Java 21 (JAVA_HOME or PENTAHO_JAVA_HOME set system-wide, or java on the PATH).

1. Unzip it, for example to C:\HelixWorker. The path may not have quotes or any of % ! ^ & | < > in it.
2. In worker.properties, set tray.url to Tray's address.
3. From an administrator command prompt:
     install-service.bat
   It asks for the registration token (from the Tray administrator) and keeps it in work\tray.token,
   readable only by the service account and administrators. To give it in a file instead:
     install-service.bat C:\path\to\token-file
4. On Administration > Tray in the Helix Console the worker appears as Pending. Compare the key
   fingerprint with the one in logs\helix-worker.out.log, and approve it.

The service is called helix-worker and runs as its own account, NT SERVICE\helix-worker. It writes
only to work\ and logs\. It starts at boot, and starts again whenever it stops, also after running
out of memory: the Tray page then shows its runs as "the worker ran out of memory".

helix-worker.exe is WinSW (see THIRD-PARTY-NOTICES.txt), configured by helix-worker.xml.

Other settings in worker.properties: worker.id, bind, port, advertised.url, slots, labels, heap.
Changes take effect on the next start:  helix-worker.exe restart
Remove the service:                     uninstall-service.bat
