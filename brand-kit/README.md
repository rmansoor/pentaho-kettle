# Brand the PDI client (brand kit)

A brand kit changes the splash picture, the window and About images, the application icons and the product name shown in
window titles. It needs no rebuild: unzip it, set one variable, start Spoon. Without a kit nothing changes.

## Kit layout

```text
my-kit/
  laf-overlay.properties   what to replace; paths are relative to this file
  images/
    splash.png             700 x 500 PNG (the splash and the About window)
    app.ico                window and task bar icon
    app-small.ico          small icon
  (more pictures as listed below)
```

`laf-overlay.properties` (see `sample/`):

```properties
splash_image=images/splash.png
splash_icon=images/app.ico
spoon_icon=images/app.ico
spoon_image=images/app.ico
spoon_image_low=images/app-small.ico
message.Spoon.Application.Name=Acme Integration
message.SplashDialog.Title=Acme Integration
```

- Picture keys: `splash_image` (PNG 700x500), `splash_icon`, `spoon_icon`, `spoon_image`, `spoon_image_low`,
  `spoon_image_high`, `Logo_image`, `Logo_sml_image`, `Logo_lrg_image`, `Credits_image`, `CorpLogo_image`,
  `CorpSwirl_image`. PNG, SVG or ICO files, 512 KB each at most, 5 MB and 50 files for the whole kit.
- Text keys: `message.<message key>=text` replaces one message of the client. The product name lives in
  `Spoon.Application.Name` (window title), `SplashDialog.Title` (splash window) and `Spoon.FatalError.Title`.
  `{0}` style parameters work where the original message has them.
- A picture the kit names but does not contain is dropped with one line on the console, and the default picture shows.
  If the whole overlay file is missing, the default look is used and a line says so.

## Check a kit

```sh
python3 brand-kit/validate_kit.py my-kit
```

It prints problems (wrong splash size, a picture outside the kit, files too large or not really PNG/ICO) and exits with 1
when the kit is not usable.

## Use a kit

Linux and macOS (before `spoon.sh`, or in `kit.env`):

```sh
export PENTAHO_DI_JAVA_OPTIONS="-Xms1024m -Xmx2048m -Dorg.pentaho.di.laf.alt=/opt/acme/my-kit/laf-overlay.properties"
./spoon.sh
```

Windows (before `Spoon.bat`, or in `kit.bat`):

```bat
SET PENTAHO_DI_JAVA_OPTIONS=-Xms1024m -Xmx2048m -Dorg.pentaho.di.laf.alt=C:\acme\my-kit\laf-overlay.properties
Spoon.bat
```

Use a kit folder path without spaces. Setting `PENTAHO_DI_JAVA_OPTIONS` replaces the default memory settings
(`-Xms1024m -Xmx2048m`), so the lines above repeat them; use your own values if you changed them.

## What a kit does not change

- The About attribution, `LICENSE.TXT`, third-party notices and the "based on Pentaho Data Integration, Apache License
  2.0" line. The About window draws them itself.
- Java packages, script names (`spoon.sh`, `pan.sh`, `kitchen.sh`, `carte.sh`), the `.kettle` folder, file formats and
  step IDs.
- The macOS app name and icon, the Windows shortcuts, installer and `.exe` icon. They are fixed when the client is built.
- The Welcome page, help links, step names and technology words such as "Pentaho" in documentation.
