# Security Policy

## Reporting a vulnerability

Please report security vulnerabilities privately. Do not open a public issue, pull request or
discussion for them.

- Use GitHub's private vulnerability reporting:
  [Report a vulnerability](https://github.com/skydoves/compose-hotswan/security/advisories/new).
- Or email **skydoves2@gmail.com**.

Include the affected version, the platform (Android, Compose Desktop, iOS simulator, or the IDE
plugin), and the steps to reproduce.

## Scope

HotSwan is a development tool. Its runtime executes code that the IDE pushes to it over a loopback
(`127.0.0.1`) socket, so it is meant only for debug builds running on development devices, emulators,
simulators and desktop machines. Do not ship it in production builds.

On Android the Gradle plugin keeps HotSwan out of release builds by default (`debugOnly = true`).
Kotlin/Native compiles one shared compilation for debug and release frameworks, so on iOS the plugin
exports its runtime on debug frameworks only and warns when a release simulator framework that links
the instrumented code is built.

Any way for HotSwan's runtime to reach a release build, or for code to be pushed into an app from
outside the developer's machine, is in scope and worth reporting.
