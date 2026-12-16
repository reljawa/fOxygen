## fOxygen v1.5

I lost access to my previous GitHub account, [Youngupdatesource](https://github.com/Youngupdatesource/fOxygen). I’m continuing fOxygen here. — RelJawa

fOxygen builds on [AxManager by fahrez182](https://github.com/fahrez182/AxManager) under the Apache License 2.0.

### What's new

- Plugin cards keep the last good still while the next banner loads. Refreshing checks the image content even when its filename or URL stays the same.
- The plugin list and update counter share one check per plugin per refresh. Search reuses precomputed names.
- ZIP installation now stages files before replacing a plugin, uses a native permission pass for default installs, and restores the previous directory on a handled install failure.
- Android app version 1.5 uses version code 30001. The Axeron API stays at 30000. The universal release supports ARM64 and ARMv7.

### Install

Verify the attached SHA-256 checksum and signing certificate before installing. Back up your data first. Restart the fOxygen server after upgrading to load the new installer.
