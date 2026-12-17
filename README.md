# TrivialCast

A tiny Android podcast player: subscribe, download, play. No ads, no accounts, no tracking.

- Search shows (Apple's public podcast directory) or paste a feed URL
- Import an OPML list of feeds
- Downloads through Android's download manager, playable offline
- Background playback with lock-screen controls, remembers your place, 1x to 2x speed

GitHub Actions builds a signed `TrivialCast.apk` on every push to `main`.
The APK is signed with a key stored in the repo's Actions secrets `SIGNING_KEY_BASE64` and `SIGNING_PASSWORD`, so each new build installs over the last one.

## Ad training

The ad finder learns phrases per show from hand edits. In the app, Settings > Ad training > Export
shares a `trivialcast-ad-training.json` file. Merge it into `app/src/main/assets/ad-training.json`
to ship those phrases as built-in defaults in the next build.
