# Test plan: CWBA-1501 PDI client brand kit

Repo rmansoor/pentaho-kettle, branch CWBA-1501-pdi-brand-kit, base helix/11.1 (public, squash merge). Built and tested locally.
Note: the story names crosswalk-data/pentaho-kettle; the work is in rmansoor/pentaho-kettle as agreed with the reviewer.

## Automated
| # | Check | Expected | Result |
|---|-------|----------|--------|
| 1 | `BrandKitOverlayTest` (9): relative image paths become file URLs next to the overlay; kit value wins, other keys keep the default; missing kit image falls back to the default; classpath image in an overlay is unchanged; non-image values (`userBaseDir=.kettle`) untouched; absolute/URL values kept; no kit or missing overlay = defaults; resolved URL opens through the VFS the image loader uses | pass | pass |
| 2 | `BrandKitMessagesTest` (4): `message.<key>` replaces a bundle text; other keys not replaced; blank ignored; `{0}` parameters filled | pass | pass |
| 3 | core module suite `mvn -o test` | 1665 run, 0 failures | pass |
| 4 | `brand-kit/tests` (15, python unittest): sample kit OK; missing overlay, missing image, wrong splash size, splash not PNG, fake PNG/ICO, path outside the kit, image over 512 KB, empty message, unknown key = warning, exit codes 0/1; `spoon.sh` and `Spoon.bat` pass `PENTAHO_DI_JAVA_OPTIONS` into the java options; the `.bat` example sets `-Dorg.pentaho.di.laf.alt=` | pass | pass |

## Live, macOS (this Mac, arm64, JDK 21, SWT cocoa)
Started the real `Splash` class (built from this branch) with and without `-Dorg.pentaho.di.laf.alt=<kit>/laf-overlay.properties`, sample kit named "Acme Integration" (plain blue 700x500 splash).
- Without the kit: `SplashDialog.Title = Pentaho Data Integration`, `Spoon.Application.Name = Spoon`, default splash.
- With the kit: `SplashDialog.Title = Acme Integration`, `Spoon.Application.Name = Acme Integration`, the kit's splash is drawn, and the licence text (LICENSE.TXT) is still drawn on it.
- Screenshots: `2027-01-01-cwba-1501-splash-default.png`, `2027-01-01-cwba-1501-splash-kit.png` (next to the report in handoffs/inbox/kiro/).
Not done: the full Spoon window (no 11.1 client assembly builds offline here: the SFTP plugin's dependencies are not in the local repository). The window title comes from the same `Spoon.Application.Name` message, checked above.

## Windows (headless check done here; screenshots need a Windows machine)
Done here: test 4 shows `Spoon.bat` puts `%PENTAHO_DI_JAVA_OPTIONS%` into the java command line and the example line sets the right property.
For the user, 3 steps on a Windows machine:
1. Unzip a PDI client built from this branch (after CWDI-537 merges) and copy `brand-kit/sample` to `C:\kit` (or use your own kit; run `python brand-kit\validate_kit.py C:\kit`).
2. In a command window: `SET PENTAHO_DI_JAVA_OPTIONS=-Xms1024m -Xmx2048m -Dorg.pentaho.di.laf.alt=C:\kit\laf-overlay.properties` then `Spoon.bat`.
3. Take screenshots of the splash and the window (title and icon in the task bar) and attach them to CWBA-1501.

## Left for after CWDI-537
Final macOS and Windows screenshots of the full client with the CrossWalk Data Integration defaults underneath the kit.
