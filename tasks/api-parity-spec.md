# QMusic Watch API compatibility repair

## Objective and acceptance criteria

- Search four categories using explicit result buckets and server pagination. A malformed response is not an empty result; a failed next page preserves visible results.
- Refresh liked songs, created playlists, and collected playlists independently. Keep each failed section's saved data. Require recognizable confirmation of playlist writes and verify a like by reading back its state.
- Show the signed-in account's daily songs without filling with radio or new releases. Preserve the 5/10-song rotation and last successful result offline. Clearly distinguish guest new songs.
- Show local history first, then merge cloud songs by MID. Sort comparable timestamps, keep the upstream order of cloud-only entries without known times, and never upload listening history.
- Try renewing renewable credentials near the upstream music-key expiry during normal online use. Keep the current same-account persistence checks. Do not treat a transient failure as logout or confuse music-key and membership expiry.
- Read song detail on demand for the quality menu. Missing file information means unknown, not unavailable. Show the actually served quality and leave unvalidated Hi-Res disabled.

## Stack, project layout and code style

Keep Kotlin 2.2, Compose, OkHttp, kotlinx.serialization and Media3. Interpret endpoint fields in the network package, coordinate account state in AppViewModel, and retain the existing data and UI layers. Example: reject a missing list with `val rows = data["songlist"] as? JsonArray ?: throw QqResponseException("QQ 音乐未返回歌曲列表")`.

## Testing and commands

Add parser fixtures and intercepted-transport Robolectric tests for response shape, next pages, partial failures, write outcomes, credential renewal and quality details. Then run the full suite and original-signer build:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintRelease :app:assembleRelease --no-daemon --console=plain '-Pkotlin.compiler.execution.strategy=in-process'
```

Verify the APK identity, original signer, unchanged version and non-debuggable build. Use synthetic data only. A live QQ/WeChat comparison and physical watch behavior are separate verification.

## Boundaries

- Always preserve account isolation, offline downloads, server feature switches and existing playback behavior. Attribute research in THIRD_PARTY.md.
- Ask first about deployment, version changes, storage migrations or adding runtime dependencies. None is needed now.
- Never persist real account fixtures, copy GPL source, bypass an entitlement, or repeat a possibly executed write after an ambiguous failure.

Verified: 358 Android JVM/Robolectric tests, Release lint, and the original-signer 0.9.16 (46) APK. Physical-watch and authorized QQ/WeChat account verification remain open.

## Search repair (2026-12-12)

The existing signed-in search attached the playback profile to a Lite search.
The legacy song/album fallback returned HTTP 500 in live checks. Use the
verified public Lite search for all four categories, regardless of sign-in,
without sending account credentials. Respect its next-page metadata.
Album results use the lowercase `albummid` field; treat the observed
`song_num: 0` placeholder as unknown until detail supplies a count.
