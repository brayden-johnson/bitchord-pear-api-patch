# BitChord + Pear API

Builds of [BitChord Desktop Revived](https://github.com/Bntagaaa/BitChord-Desktop-Revived) with a
replica of Pear Desktop's **API Server** plugin (`/api/v1`, port 26538), so anything written
against Pear (stream overlays, Stream Deck, bots) can drive BitChord without changes.

This repository does not fork BitChord. It holds the patch and a workflow that builds each new
upstream release with the patch applied:

| File | What it is |
|---|---|
| `PearCompatApi.kt` | The whole API: one Kotlin file on BitChord's bundled Ktor server |
| `apply-patch.ps1` | Copies that file in, adds the one-line start hook to `Main.kt`, and (optionally) points the in-app updater at this repo |
| `.github/workflows/sync-build.yml` | Every 6 h: if upstream has a release this repo hasn't built, build it and publish it here under the same tag |

## Setup

1. Create a new GitHub repository and push this folder's contents to it.
2. Optional, for Last.fm scrobbling: create an API account at <https://www.last.fm/api/account/create>
   and add its key and shared secret as repository secrets `LASTFM_API_KEY` and `LASTFM_SECRET`.
3. Run **Actions → Sync upstream release and build → Run workflow** once. After that it runs on its own.
4. Install from this repo's Releases. The in-app updater in these builds checks this repo, not upstream,
   so updating from inside BitChord keeps the API.

If a run fails, upstream changed something the patch relies on (usually the `Main.kt` start line or
`DesktopPlaybackService`). Fix the patch, then re-run the workflow with **force**.

## Build locally

Needs JDK 21 (Gradle 8.11 can't run on newer JDKs):

```powershell
./apply-patch.ps1 -Source C:\path\to\BitChord-Desktop-Revived
cd C:\path\to\BitChord-Desktop-Revived
.\gradlew.bat :desktopApp:run
```

## Configuration

Environment variables (or the `-D` system properties next to them):

| Variable | Default | |
|---|---|---|
| `BITCHORD_PEAR_API` / `bitchord.pearapi.enabled` | on | `0` or `false` turns the server off |
| `BITCHORD_PEAR_API_HOST` / `bitchord.pearapi.host` | `0.0.0.0` | `127.0.0.1` for this PC only |
| `BITCHORD_PEAR_API_PORT` / `bitchord.pearapi.port` | `26538` | Pear's port; Pear and BitChord can't both use it |
| `BITCHORD_PEAR_API_AUTH` / `bitchord.pearapi.auth` | `AUTH_AT_FIRST` | `NONE` skips tokens, as in Pear |

Authentication works like Pear's: a client calls `POST /auth/{id}`, BitChord asks you to
**Allow** or **Deny**, and the client receives a JWT to send as `Authorization: Bearer …`
(or as `?token=` on the WebSocket). Approved client ids and the signing secret are kept in
the Java preferences store under `com/music/bitchord/pearapi`.

Last.fm can also be enabled on any build, without rebuilding, by setting
`BITCHORD_LASTFM_API_KEY` and `BITCHORD_LASTFM_API_SECRET` before launching BitChord.

## Parity with Pear

Every Pear `api/v1` route exists with the same method, path, request body and response shape.
Where BitChord behaves differently:

| Route | Difference |
|---|---|
| `GET /song` | `views` is always `0`; `uploadDate` and `tags` are omitted |
| `GET /queue` | Items are built in YouTube Music's `playlistPanelVideoRenderer` shape (title, bylines, thumbnail, length, `videoId`, `selected`); fields like `menu` or `badges` are absent; `continuation` is always `null` |
| `DELETE /queue/{index}` | The track that is playing can't be removed (BitChord's rule) |
| `DELETE /queue` | Keeps the playing track; everything else is removed |
| `POST /like`, `/dislike` | Toggles the rating on your account like Pear, but the heart in the open window only updates on BitChord's next library sync |
| `POST /fullscreen` | Accepted and ignored; `GET /fullscreen` always reports `false` |
| `POST /search` | Returns YouTube Music's raw search response, as Pear does |
| WebSocket | Same messages (`PLAYER_INFO`, `VIDEO_CHANGED`, `PLAYER_STATE_CHANGED`, `POSITION_CHANGED`, `VOLUME_CHANGED`, `REPEAT_CHANGED`, `SHUFFLE_CHANGED`), from state checked every 250 ms |
| `/swagger`, `/doc` | Not served |

During a Listen Together party where only the host may control playback, queue edits are ignored,
as they are for BitChord's own Cross Control.
