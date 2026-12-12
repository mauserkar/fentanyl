# Fentanyl

Fentanyl is a self-contained Android toolbox for SSH and HTTP proxying. It turns an
Android device into:

- a local **SSH server** backed by Apache MINA SSHD,
- an **HTTP/1.1 forward proxy** with HTTPS `CONNECT` tunnelling,
- an **SSH client** with an on-device terminal and `-L` / `-R` / `-D` port forwarding.

Everything runs inside the app sandbox — no root, no native binaries, and no companion
server.

> [!WARNING]
> Starting the SSH server or the HTTP proxy opens a listening socket on every network
> interface. Configure credentials before enabling either service and never expose them
> on untrusted networks.

## Features

### SSH server

- Apache MINA SSHD 2.14 over the NIO2 transport (Android API 26+ compatible).
- Persistent Ed25519 host key, generated on first start and encrypted at rest.
- Password authentication and public-key authentication (`ssh-ed25519` / `ssh-rsa`)
  against keys managed in the app.
- Interactive `/system/bin/sh` shell and one-shot command execution inside the app
  sandbox.
- Optional `direct-tcpip` forwarding (client-side `ssh -L`); agent forwarding, X11
  forwarding and remote listening are disabled.
- SFTP is intentionally not implemented.
- Foreground service with an ongoing notification while either the SSH server or the
  proxy is active.

### HTTP/HTTPS proxy

- HTTP/1.1 forward proxy plus `CONNECT` tunnels for HTTPS.
- Optional HTTP Basic authentication via `Proxy-Authorization`.
- Bounded concurrency (64 clients), header/upstream/tunnel timeouts and clean shutdown.
- Configurable listening port with validation and cross-service conflict detection.
- No TLS interception: HTTPS traffic is tunnelled end to end.

### SSH client

- Saved connection profiles with password or private-key authentication.
- Trust-on-first-use (TOFU) host key verification with a persistent known-hosts store
  and mismatch detection.
- Interactive terminal with ANSI parsing, colour support, scrollback and an extra keys
  bar.
- Local (`-L`), remote (`-R`) and dynamic SOCKS (`-D`) port-forwarding rules per profile.

### Keys, logs and network information

- Generate Ed25519 or RSA 2048-bit key pairs, import private keys (OpenSSH/PEM, optional
  passphrase) and manage server-authorized public keys.
- In-memory connection log (last 500 entries) for SSH server, proxy and SSH client
  events, with credentials and authorization headers redacted.
- Local interface and public IP discovery on the Home tab.

## Screens

| Tab    | Purpose                                                                 |
| ------ | ----------------------------------------------------------------------- |
| Home   | Local/public IP, start/stop SSH server and HTTP proxy, live status       |
| Server | SSH server and proxy settings, host key fingerprint, credentials         |
| Client | SSH profiles, connect, port-forwarding rules, terminal entry point       |
| Keys   | Private keys and server-authorized public keys                           |
| Logs   | Filterable connection, authentication and forwarding events              |

## Requirements

- Android 8.0 (API 26) or newer.
- JDK 17 and Android SDK 35 (`compileSdk`/`targetSdk` 35, build-tools 35.0.0) to build.
- Gradle 8.9; the wrapper properties are pinned to that version.

## Build

### Local build

The Gradle wrapper JAR is not committed. If `gradle/wrapper/gradle-wrapper.jar` is
missing from your checkout, bootstrap it once with a local Gradle 8.9 installation:

```bash
gradle wrapper --gradle-version 8.9 --no-daemon
```

Then run the usual tasks:

```bash
./gradlew testDebugUnitTest --no-daemon   # JVM unit tests
./gradlew assembleDebug --no-daemon       # debug APK
./gradlew assembleRelease --no-daemon     # release APK (minified)
```

Build outputs are written to `app/build/outputs/apk/{debug,release}/`.

### Containerized build

`build-tools/build-apk.sh` builds and tests inside a reproducible JDK 17 + Android SDK
35 + Gradle 8.9 container, so no local Android SDK or NDK is required. It uses Docker
or Podman (or `CONTAINER_ENGINE` if set) and caches Gradle in a named volume.

```bash
./build-tools/build-apk.sh --test      # JVM unit tests
./build-tools/build-apk.sh --debug     # debug APK (default)
./build-tools/build-apk.sh --release   # release APK
./build-tools/build-apk.sh --rebuild   # rebuild the container image first
```

### Release signing

Release builds read the signing configuration from these environment variables:

| Variable                    | Purpose                          |
| --------------------------- | -------------------------------- |
| `ANDROID_KEYSTORE_PATH`     | Path to the JKS/PKCS12 keystore  |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password                |
| `ANDROID_KEY_ALIAS`         | Signing key alias                |
| `ANDROID_KEY_PASSWORD`      | Signing key password             |

When all four are set, the release build is signed with that key. Otherwise it falls
back to debug signing, which is fine for local testing but not for distribution.
Never commit keystores or passwords.

## Usage

1. Install an APK, for example `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
2. Configure credentials before starting a service:
   - **SSH server:** set a password and/or add an authorized public key in **Keys**, then
     enable the authentication methods you need in **Server**.
   - **HTTP proxy:** optionally enable Basic authentication and set a username/password
     in **Server**.
3. Start the SSH server and/or the proxy from **Home**; both share one foreground
   service notification.

### SSH server

Defaults: port `2103`, username `android`.

```bash
# Password authentication
ssh -p 2103 android@<device-ip>

# Public-key authentication (Ed25519 or RSA key added to the Keys tab)
ssh -i ~/.ssh/id_ed25519 -p 2103 android@<device-ip>
```

The server uses `/system/bin/sh` inside the app sandbox. It is not a root shell and not
a full Linux distribution.

### HTTP/HTTPS proxy

Defaults: port `3030`, username `proxy`, authentication disabled.

```bash
# Plain HTTP
curl -x http://<device-ip>:3030 http://example.com

# HTTPS through CONNECT
curl -x http://<device-ip>:3030 https://example.com

# With Basic authentication enabled
curl -x http://proxy:<password>@<device-ip>:3030 https://example.com
```

You can also point a device or browser Wi-Fi proxy at `<device-ip>:3030`.

### SSH client and port forwarding

Create a profile in **Client**, choose password or private-key authentication, optionally
add forwarding rules, and connect. A successful connection opens the terminal. Remote
forwarding requires an SSH server that permits it. The profile summary displays rules
such as `-L 127.0.0.1:8080 -> 127.0.0.1:80`.

## Configuration defaults

| Setting                      | Default                                  |
| ---------------------------- | ---------------------------------------- |
| SSH listening port           | `2103`                                   |
| SSH username                 | `android`                                |
| SSH password auth            | Enabled (no password until configured)   |
| SSH public-key auth          | Enabled (no authorized keys by default)  |
| SSH `direct-tcpip` forwarding| Enabled                                  |
| Proxy listening port         | `3030`                                   |
| Proxy username               | `proxy`                                  |
| Proxy Basic authentication   | Disabled                                 |
| Allowed port range           | `1025`–`65535`                           |

Changing a port to the port used by the other service is rejected.

## Security model

- App-private storage only; Android backup is disabled (`allowBackup="false"` plus
  extraction rules).
- Passwords and private keys are stored in an AES-256-GCM encrypted vault
  (`filesDir/vault.enc`). The vault key is a non-exportable Android Keystore key, and
  every write uses a fresh IV.
- Password and proxy Basic credentials are compared in constant time.
- Credentials, private keys and `Proxy-Authorization` values are redacted from logs and
  from `toString()` output.
- The SSH client uses TOFU host key verification and blocks connections on a key
  mismatch until the user resolves it.
- The SSH server disables SFTP, agent/X11 forwarding and remote listening. Direct TCP
  forwarding can be turned off in settings.
- The HTTP proxy does not terminate TLS and has no authentication by default. Enable
  Basic authentication and only use trusted networks.
- Shell sessions run as the app UID, not as root.

## Architecture

- Single-activity Jetpack Compose UI with Material 3; each screen has a ViewModel
  exposing `StateFlow` state.
- Manual dependency injection in `AppContainer`, created once by `fentanylApp`.
- Apache MINA SSHD for both server and client, with BouncyCastle and EdDSA providers.
- Protocol logic lives in JVM-testable controllers
  (`SshServerController`, `HttpProxyServerController`, `SshClientSessionManager`) rather
  than Android framework classes.
- `SshServerService` is a foreground service (`specialUse` on API 34+) shared by the SSH
  server and the proxy.

```text
app/src/main/java/com/fentanyl/
├── server/      SSH server, foreground service, authenticators, system shell
├── proxy/       HTTP/1.1 + CONNECT proxy, request parser, Basic auth
├── client/      SSH client session, profiles, known hosts, TOFU verifier
├── security/    AES-GCM vault, Android Keystore access, SSH key management
├── terminal/    ANSI parser, terminal buffer and Compose terminal view
├── network/     Local interface and public IP discovery
├── logging/     In-memory connection log
└── ui/          Compose screens and view models
app/src/test/    JVM unit and integration tests
build-tools/     Reproducible containerized build
.github/         GitHub Actions CI/CD workflow
```

## Testing

The JVM test suite covers the proxy parser and controller, SSH server/client behaviour,
authentication and host keys, encrypted storage, key management, terminal parsing and
UI view models. An end-to-end SSH integration test exercises the server and client
together. Run everything with:

```bash
./gradlew testDebugUnitTest --no-daemon
```

or, without a local Android SDK:

```bash
./build-tools/build-apk.sh --test
```

## CI/CD

The pipeline is defined in `.github/workflows/ci.yml` (GitHub Actions) and replaces the
former GitLab CI configuration. It pins JDK 17, Android SDK 35 and Gradle 8.9.

| Job             | Trigger                                                        | Output                              |
| --------------- | -------------------------------------------------------------- | ----------------------------------- |
| Unit tests      | Every push, pull request and manual run                        | JUnit reports as an artifact        |
| Debug APK       | Pull requests                                                  | `fentanyl-debug-apk` artifact       |
| Release APK     | Push to the default branch, tags, manual run                   | `fentanyl-release-apk` artifact     |
| GitHub Release  | Tags                                                           | Release with the APK attached       |

Pushes to the default branch whose commit message starts with `release: ` are skipped
for the release build, matching the previous pipeline's behaviour.

### CI signing secrets

Configure these repository secrets to sign release APKs in CI:

| Secret                      | Description                                          |
| --------------------------- | ---------------------------------------------------- |
| `ANDROID_KEYSTORE_BASE64`   | Base64-encoded JKS/PKCS12 keystore                   |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password                                    |
| `ANDROID_KEY_ALIAS`         | Signing key alias                                    |
| `ANDROID_KEY_PASSWORD`      | Signing key password                                 |

If `ANDROID_KEYSTORE_BASE64` is not set, CI produces a debug-signed release APK. When it
is set, all four values are required.
