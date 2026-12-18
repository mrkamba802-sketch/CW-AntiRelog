# CW-AntiRelog

Paper plugin for Minecraft 1.21.4 (Java 21).

## Build
Run `mvn clean package`. The plugin JAR is created in `target/`.

A GitHub Actions workflow builds the JAR on every push and uploads it as an artifact.

## Install
Copy the generated `CW-AntiRelog-1.0.0.jar` into the server's `plugins/` directory, start the server once, then edit `plugins/CW-AntiRelog/config.yml` and restart.

Permission: `cwantirelog.bypass` (default: OP).