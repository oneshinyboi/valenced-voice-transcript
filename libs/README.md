# Vendored Valenced plugin API

Maven artifacts copied from a local `publishToMavenLocal` of the Valenced repository, so this
project builds without GitHub Packages credentials.

- Source: https://github.com/Valenced/valenced (commit `9ca0d58`, `1.1.0`)
- Artifacts: `app.valenced:api`, `app.valenced:core`, `app.valenced:core-android`
- Licence: GPL-3.0

Refresh by running `./gradlew :core:publishToMavenLocal :android:api:publishToMavenLocal` in a
Valenced checkout, then copying `~/.m2/repository/app` over this directory.
