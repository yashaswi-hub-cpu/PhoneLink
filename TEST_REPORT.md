# Test report

## What ran, where
* Date: 2026-11-09T01:31:16Z on openjdk version "21.0.12.1" 2026-08-18
* Compiled with javac 21 (`-source 17 -target 17`) the sync package under `app/src/main/java/com/phonelink/app/sync/` and the tests under `app/src/test/java/com/phonelink/app/sync/`.
* The tests start a real HTTP server on 127.0.0.1 (JDK `HttpServer`) in front of the real `SyncServerCore`, and the sync engine talks to it through the real `HttpRemote` client over sockets. "Other phone offline" = that server drops connections; "link cut" = the client stream is cut after N bytes.
* No JUnit jar was available offline, so they were run with a minimal stand-in (`@Test/@Before/@After`, `Assert`); the files are standard JUnit 4 and GitHub Actions runs them with real JUnit (`gradle testDebugUnitTest`).

## Result
```
Run: 2026-11-09T01:31:16Z on openjdk version "21.0.12.1" 2026-08-18
PASS  SyncEngineTest.onlySelectedFilesAndFoldersAreSynced
PASS  SyncEngineTest.selectingAFolderDropsNarrowerSelectionsAndIgnoresCoveredOnes
PASS  SyncEngineTest.newModifiedChangesFlowBothWays
PASS  SyncEngineTest.zeroByteFilesSync
PASS  SyncEngineTest.renamesAreMovedNotResent
PASS  SyncEngineTest.deletionsGoToTrashOnTheOtherSide
PASS  SyncEngineTest.bigDeleteBatchIsHeldUntilApproved
PASS  SyncEngineTest.missingLocalFolderIsAnErrorNotADeletion
PASS  SyncEngineTest.unavailableStorageOnTheOtherPhoneIsAnErrorNotADeletion
PASS  SyncEngineTest.lostStateFileNeverDeletesAnything
PASS  SyncEngineTest.editsOnBothPhonesKeepBothCopiesOnBoth
PASS  SyncEngineTest.conflictWhenLocalIsNewer
PASS  SyncEngineTest.sameEditOnBothPhonesIsNotAConflict
PASS  SyncEngineTest.deletedHereButChangedThereComesBack
PASS  SyncEngineTest.changedHereButDeletedThereGoesBack
PASS  SyncEngineTest.offlineChangesAreQueuedAndSentWhenTheLinkReturns
PASS  SyncEngineTest.linkLostInTheMiddleStopsCleanlyAndContinuesLater
PASS  SyncEngineTest.interruptedDownloadResumesFromWhereItStopped
PASS  SyncEngineTest.interruptedUploadResumesAndIsInvisibleUntilComplete
PASS  SyncEngineTest.stateSurvivesOddNamesAndRestart
PASS  SyncEngineTest.stopSyncingKeepsLocalCopyAndForgetsState
PASS  ProtocolTest.missingStorageIsNotReportedAsMissingFile
PASS  ProtocolTest.commitIsRefusedIfTheFileChangedMeanwhile
PASS  ProtocolTest.newFileCommitRefusesToReplaceAnExistingOne
PASS  ProtocolTest.putCannotLeaveAGapAndTreeStatMoveWork
PASS  ProtocolTest.readFromOffset
PASS  ProtocolTest.onlyLocalNetworksAreServed
PASS  ProtocolTest.wrongTokenIsDenied
PASS  ProtocolTest.pathsCannotLeaveTheStorage
PASS  ProtocolTest.corruptUploadIsRejectedByChecksum

30 passed, 0 failed
```

## Do the tests catch regressions? (safeguards deliberately broken, one at a time)
| Broken on purpose | Tests that failed |
|---|---|
| delete-approval hold removed | bigDeleteBatchIsHeldUntilApproved |
| "file unchanged?" check on commit removed | commitIsRefusedIfTheFileChangedMeanwhile, newFileCommitRefusesToReplaceAnExistingOne |
| replaced file deleted instead of trashed | newModifiedChangesFlowBothWays |
| missing-local-folder guard removed | missingLocalFolderIsAnErrorNotADeletion |
| unavailable storage reported as "not found" | missingStorageIsNotReportedAsMissingFile |

## NOT tested (no evidence exists)
* Everything in Kotlin / Android: the NanoHTTPD routes, screens, SyncService, WorkManager job, Browser/Main/Manifest changes. Not compiled here (no Kotlin compiler or Android SDK in this environment, no network). The first GitHub build is the first compile.
* Real phones, real Wi-Fi/hotspot, scoped-storage behaviour (e.g. `setLastModified` on shared storage), Doze/battery behaviour, Tailscale, large-file speed.
* Remote access with both devices online: only the identical HTTP protocol over loopback was tested.
* Local-file browsing screen and "Restore from trash" screen (UI); the underlying folder layout is covered, the screen is not.
