# CarLife runtime merge

CarLife is packaged as an appended DEX and high type IDs in the primary `0x7f`
resource package inside the normal DiPlay APK, so the installed package remains
`com.gtmc.app.fengyunyx.b819`. The current runtime is a local, ignored input under
`.private/carlife/runtime-hud`; no CarLife source or binary is committed to this
repository.

## Runtime layout

```text
.private/carlife/runtime-hud/
  resources.apk          CarLife resources prepared for the primary 0x7f package
  dex/carlife1.dex       rewritten CarLife DEX
  lib/{armeabi-v7a,arm64-v8a}/*.so  CarLife native libraries
  assets/*               CarLife assets
  META-INF/services/*    relocated service descriptors
```

The current profile uses `百度CarLife_2026.01.02.2300.apk` (SHA-256
`a200addda9ef1d61b0427272277f462c3b251c2ed6ebe06b04629ffd24ad996f`). REA/JADX
source and evidence are kept under `.private/carlife/new/source` and
`.private/carlife/new/rea`. `provision_runtime_2026.py` rewrites the DEX
namespace into `carlife.*`, preserves the shared `androidx.graphics.path`
classes, maps CarLife resource IDs into high type IDs of the primary `0x7f`
package, and assembles the runtime without recompiling the binary resources.
`merge_runtime.py` combines both resource type sets into one package, so
Android 7 does not need a secondary-resource-package loader.

切换协议时，`CarLifeSession` 负责取消旧连接的重试。运行时需使用当前
`prepare_smali_2026.py` 生成，以便断开事件、手动断开和连接请求都经过会话控制。

```powershell
python scripts\carlife\provision_runtime_2026.py --help
```

## Build and package

The Gradle build produces the base APK; CarLife classes, resources, native
libraries and assets are appended by `merge_runtime.py`:

```powershell
cd project
.\gradlew.bat -PdiplaySourceOnly=true -PdiplayCarLifeRuntime=.private\carlife\runtime-hud :mobile:assembleDebug
python scripts\carlife\package_debug.py
```

`package_debug.py` merges `mobile/build/outputs/apk/debug/mobile-debug.apk`,
stores native libraries uncompressed (`extractNativeLibs=false`), runs
`zipalign -p 4`, signs with the debug keystore, and verifies alignment and
signatures. The result is `.private/carlife/output/DiPlay-CarLife-2026-debug.apk`.
Pass `--keystore`, `--ks-alias`, `--ks-pass` and `--key-pass` for another key.

The source-only command above produces a validation package without MFi
authentication. For an installable full or dual-protocol package, provision the
user-supplied Camry identity at `.private/runtime-assets/offline-mfi/` and use
the normal build without `-PdiplaySourceOnly=true`; the default full build
includes those two files automatically. Package with the CarLife runtime
selected for that release, then verify that both authentication entries and the
expected runtime are present before delivery.

## Overlay onto an auth-bearing APK

When a CarLife-enabled build must keep authentication assets already present in
an upstream APK, `package_with_auth_base.py` overlays the existing build on that
base. It preserves `assets/offline-mfi/*` from the base as opaque entries,
replaces the app code, resources, native libraries and other assets from the
CarLife build, then runs `zipalign -p 4`, signs and verifies the result.

```powershell
python scripts\carlife\package_with_auth_base.py `
  --base <upstream-auth-base.apk> `
  --overlay .private\carlife\output\DiPlay-CarLife-2026-hud-debug.apk `
  --output .private\carlife\output\DiPlay-CarLife-2026-hud-authbase-debug.apk
```

The overlay must not contain `assets/offline-mfi/*`; the script fails instead
of replacing or merging authentication entries.

The runtime contains 32-bit and 64-bit ARM native libraries. DiPlay's own
`abiFilters` still decide the packaged ABIs. LDPlayer 5 Android 7.1 uses ARM
translation for verification; the real head unit must be checked separately
for its selected ABI and `libencryption.so` loading. Build, signature and
emulator checks do not establish USB, wireless, audio, microphone, HUD or
video behavior on a vehicle.
