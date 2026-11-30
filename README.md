# Tsukiyo Overlay APK

This repository distributes the **APK only**. The application source and overlay patches remain in the private IASMR development repository.

## Download

Open the [Releases](https://github.com/2634866649-art/Tsukiyo-Overlay-APK/releases) page and download the latest `tsukiyo-overlay-debug.apk`.

## Build workflow

The build workflow checks out the private source repository at `prototype/tsukiyo-overlay`, applies the overlay patch to the pinned Tsukiyo upstream revision, runs unit tests, builds the debug APK, and publishes it as a release asset.

The repository maintainer must add a repository Actions secret named `SOURCE_REPO_TOKEN` with read-only Contents access to `2634866649-art/IASMR`.
