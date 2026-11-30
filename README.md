## Clash Meta for Android

A Graphical user interface of [Clash.Meta](https://github.com/MetaCubeX/Clash.Meta) for Android

### Feature

Feature of [Clash.Meta](https://github.com/MetaCubeX/Clash.Meta)

### Node Delay Test

The node list tests each displayed proxy against `https://www.youtube.com/generate_204`, with a 5-second timeout per proxy and at most 10 concurrent manual requests. Each completed result appears immediately in every group containing the same node. Testing state and cancellation are also shared across those groups. Labels use English in every app language: successful requests show only their delay as ASCII digits, with milliseconds as the implicit unit; failures show red `ERR`, and timeouts show red `T/O`. Untested and pending nodes have no delay label. Reject and reject-drop outbounds, including selector groups whose selected exit rejects traffic, stay blank until processed by a manual test, then show `N/A` in the normal text color without making a network request or recording a failure. Starting another test clears their previous label along with other pending results. Failure details and elapsed time are available in the application log.

Automatic health checks use URLs and intervals set in the active profile; groups without a configured or inherited URL use `https://www.youtube.com/generate_204` by default. Loading another profile cancels pending manual tests and clears their results.

Selector, URL-test and fallback group cards display the result of their currently selected node, following nested selections to the actual outbound. Each core snapshot resolves a selection and reads a target's history once. Every card referring to that target reads the same display-state object, including cards being rebuilt on the same page. Groups and their selected node share one manual probe per batch and one result; a selection change immediately binds the card to the new node's state. Results still arriving for the old node update that node only. Load-balance groups have no unique selected outbound and retain their own probe result.

### Manual Node Switching

While the proxy service is running, successfully selecting a different node immediately closes all active TCP and UDP connections managed by the core, including direct connections and connections using other groups. New connections use the updated selection and the existing routing rules. The core and VPN stay running. Selecting the current node, a failed selection, or restoring saved selections when loading a profile keeps existing connections intact. A failed selection preserves the saved choice and the current UI selection. Interrupted applications reconnect according to their own retry behavior.

### Runtime Diagnostics

Opening the app or its log list saves new process-exit records reported by Android 11 and later, together with the most recent service stop reason, in the existing log history. Records include the process, time, system reason and original description. System termination, application crashes and explicit service stops can therefore be distinguished without relying on a live log capture. A system's description may contain vendor-specific codes whose meaning varies by device.

[<img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png"
     alt="Get it on F-Droid"
     height="80">](https://f-droid.org/packages/com.github.metacubex.clash.meta/)

### Requirement

- Android 5.0+ (minimum)
- Android 7.0+ (recommend)
- `armeabi-v7a` , `arm64-v8a`, `x86` or `x86_64` Architecture

### Build

1. Update submodules

   ```bash
   git submodule update --init --recursive
   ```

2. Install **OpenJDK 11**, **Android SDK**, **CMake** and **Golang**

3. Create `local.properties` in project root with

   ```properties
   sdk.dir=/path/to/android-sdk
   ```

4. (Optional) Custom app package name. Add the following configuration to `local.properties`.

   ```properties
   # config your ownn applicationId, or it will be 'com.github.metacubex.clash'
   custom.application.id=com.my.compile.clash
   # remove application id suffix, or the applicaion id will be 'com.github.metacubex.clash.alpha'
   remove.suffix=true
   ```

5. Create `signing.properties` in project root with

   ```properties
   keystore.path=.signing/cmfa-release.p12
   keystore.password=<key store password>
   key.alias=<key alias>
   key.password=<key password>
   ```

6. Build

   ```bash
   ./gradlew app:assembleAlphaRelease
   ```

### Release Signing in GitHub Actions

Configure these repository Actions secrets from the same PKCS12 keystore used for local releases:

| Secret | Value |
| --- | --- |
| `SIGNING_KEYSTORE_BASE64` | The keystore file encoded as a single Base64 string |
| `SIGNING_STORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_ALIAS` | Private-key alias |
| `SIGNING_KEY_PASSWORD` | Private-key password |

Both release workflows run `.github/scripts/PrepareSigning.java` with Java 21 before compiling. It checks all four values, opens the keystore and private key, and verifies the certificate against the release certificate fingerprint recorded in that script. It writes `.signing/ci-release.p12` and `signing.properties` only after validation. Use a clean workspace for this step. The files and passwords are excluded from source control; the workflow logs only the public certificate fingerprint.

Pushes to `main` build and publish the Alpha variant (`com.github.metacubex.clash.alpha`). The manually dispatched release workflow builds Meta (`com.github.metacubex.clash.meta`), matching the installed Meta application's package and release certificate. Android updates also require a compatible version code. Build Debug uses a debug certificate and is intended for compilation checks.

### Automation

APP package name is `com.github.metacubex.clash.meta`

- Toggle Clash.Meta service status
  - Send intent to activity `com.github.kr328.clash.ExternalControlActivity` with action `com.github.metacubex.clash.meta.action.TOGGLE_CLASH`
- Start Clash.Meta service
  - Send intent to activity `com.github.kr328.clash.ExternalControlActivity` with action `com.github.metacubex.clash.meta.action.START_CLASH`
- Stop Clash.Meta service
  - Send intent to activity `com.github.kr328.clash.ExternalControlActivity` with action `com.github.metacubex.clash.meta.action.STOP_CLASH`
- Import a profile
  - URL Scheme `clash://install-config?url=<encoded URI>` or `clashmeta://install-config?url=<encoded URI>`

### Contribution and Project Maintenance

#### Meta Kernel

- CMFA uses the kernel from `android-real` branch under `MetaCubeX/Clash.Meta`, which is a merge of the main `Alpha` branch and `android-open`.
  - If you want to contribute to the kernel, make PRs to `Alpha` branch of the Meta kernel repository.
  - If you want to contribute Android-specific patches to the kernel, make PRs to  `android-open` branch of the Meta kernel repository.

#### Maintenance

- When `MetaCubeX/Clash.Meta` kernel is updated to a new version, the `Update Dependencies` actions in this repo will be triggered automatically.
  - It will pull the new version of the meta kernel, update all the golang dependencies, and create a PR without manual intervention.
  - If there is any compile error in PR, you need to fix it before merging. Alternatively, you may merge the PR directly.
- Manually triggering `Build Pre-Release` actions will compile and publish a `PreRelease` version.
- Manually triggering `Build Release` actions will compile, tag and publish a `Release` version.
  - You must fill the blank `Release Tag` with the tag you want to release in the format of `v1.2.3`.
  - `versionName` and `versionCode` in `build.gradle.kts` will be automatically bumped to the tag you filled above.
