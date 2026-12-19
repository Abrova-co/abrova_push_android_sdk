# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.27] - 2026-12-19
### Added
- `notificationTag`: a new notification replaces the visible one that has the same tag (text, image, buttons, data
  and link) and alerts again. An older push that arrives late never replaces a newer one. With
  `notificationTagSilent` it updates quietly. Pushes without a tag, `collapseKey` and `threadId` work as before.
- `AbrovaPush.getInitialAction()`: the notification button that opened the app, with the notification's title, text,
  data and message id. Returned once; null when the app was not opened by a button. Call it after `init`.
- `AbrovaPush.setActionCallbackActive()`, for frameworks such as Flutter: keeps a button press for `getInitialAction()`
  while the app's code has stopped but its process is still alive.
### Fixed
- A tap on a notification was lost when Android had ended the process of an app that was still in recent apps. `init`
  now stores it for `getInitialMessage()`.

## [0.1.26] - 2026-11-30
### Fixed
- Release apps with R8 (Android Gradle Plugin 8 and 9) never connected ("Error locating the logging class"): the SDK now
  brings the rules it needs. Flutter apps and apps that also use Abrova Sync were not affected.
- Release apps with Android Gradle Plugin 9 stopped at launch ("Failed to create an instance of class
  androidx.work.impl.WorkDatabase"). The WorkManager dependency is gone; the SDK never used it.
- When Android stopped the app's process, notifications waited until the app was opened. The connection now comes back
  by itself with the process. (If Android 12 or newer refuses it, they still wait until the app is opened.)
- After an update of the app, notifications waited until it was opened. The connection now starts again right after the
  update.
- On Android 8.1 and older, an update of the app ended in a crash in the background.
- After `unregister()`, a restart of the phone no longer connects again.

## [0.1.25] - 2026-11-23
### Added
- In-app messages whose trigger is "App open" or "Session start" now show by themselves, as in the computer SDK:
  "App open" each time the app comes to the front, "Session start" at its first start and when it comes back after
  30 minutes or more. Before, they showed only if the app called `triggerInAppOnAppOpen()` /
  `triggerInAppOnSessionStart()` itself. Apps that still call them are fine: a second trigger within a few seconds is
  ignored, so nothing shows twice. `AbrovaPushConfig(autoInAppTriggers = false)` keeps the old behaviour.
- `AbrovaPushConfig(askNotificationPermission = false)`: the SDK never asks for permission to show notifications;
  ask at the moment that suits your app with `AbrovaPush.requestNotificationPermission(activity)`. Default `true`
  (unchanged).
### Fixed
- The permission prompt could appear before `init()` (a cross-platform plugin attaches to the screen first); it now
  waits for `init()` and follows `askNotificationPermission`.

## [0.1.24] - 2026-11-22
### Added
- Notifications turned off: `AbrovaPush.areNotificationsEnabled()`, `setNotificationPermissionListener { enabled -> }`
  (checked at `init()` and each time the app comes to the front, e.g. back from Settings) and
  `openNotificationSettings()` (this app's notification page). The SDK also tells Abrova, so the Console shows these
  devices and why their messages were not seen. Turning notifications off in Settings stops the app on Android 13+;
  the change is reported at the next start.
- In-app messages update at once: when you publish or change one in the Console, apps that are open fetch the list
  again within a minute and show a message whose trigger is session start. Unchanged lists cost almost nothing.
- Banner position: `InAppMessageContent.position` (`top` or `bottom`, as chosen in the Console); translations keep it.
### Changed
- The built-in in-app display looks like the Console's preview: image 2:1 in a modal and full screen, 3:1 in a card,
  a small square in a banner; a banner at the top or the bottom with its buttons; a card at the bottom without dimming;
  close button on the image corner (left for right-to-left text); button styles as in the Console.
### Fixed
- After a message was handed to a Flutter or React Native app, no later in-app message could show in that session.
- Back on a modal or full-screen message now closes the message instead of the screen behind it, and a message whose
  screen was closed no longer blocks the next one.

## [0.1.23] - 2026-11-18

### Added
- Error reports say why. With `sendDiagnostics` on (the default), the SDK's own error counts now also carry a short
  reason from a fixed list (for example `timeout`, `dns`, `tls`, a connection or HTTP status code), the port and the
  network type (Wi-Fi or mobile). Never a message, address, user or device detail. Turn it off with
  `sendDiagnostics = false`, as before.
- New error code `1007 CONNECTION_SETUP_FAILED`: a connection that failed while it was being set up, before any
  network traffic. It was reported as `9999 UNKNOWN_ERROR` before.

### Security
- Tokens and passwords are never written to the log; the registration answer is logged with them masked.

## [0.1.22] - 2026-11-15

### Added
- Chat-style (conversation) notifications. A message whose `data` has a `conversationId` is shown with Android's
  MessagingStyle: the sender's round photo (`senderAvatarUrl`, else a letter), the conversation's messages stacked in
  one notification, the group name for groups, and on Android 11+ the chat in the phone's Conversations section.
  Keys: `conversationId` (required), `senderName`, `senderId`, `senderAvatarUrl`, `conversationTitle`, `conversationIsGroup`. Messages without `conversationId` look as before.

## [0.1.21] - 2026-11-06

### Added
- Notification channels. Define channels in Abrova Console (each with its own importance, vibration and sound) and
  send a message with `channelId`.
  - The SDK creates the project's channels at registration, so they show in the app's notification settings before
    the first message, and shows each message on its channel.
  - A `channelId` that is not a Console channel is used as a channel your app created itself; if there is none, the
    default channel is used.
  - When a channel's importance, vibration or sound changes in the Console, the SDK replaces the channel.
  - Before Android 8 the channel's sound and vibration apply to each notification.
- `AbrovaPushMessage.channelId` and `AbrovaPushMessage.channel`.

## [0.1.20] - 2026-11-01

### Fixed
- After a device restart, messages sent to this device arrive without the app being opened first.
- A message shown just before the app was closed is confirmed as delivered when it arrives again, so it is not sent repeatedly.

## [0.1.19] - 2026-10-28

### Added
- Opened, clicked and dismissed tracking: tapping a notification reports it as `opened`, tapping an action button as `clicked` (with the action's id), and swiping it away as `dismissed`. Sent in the background once per message, retried briefly when offline; opening the app never waits for it. Taps are picked up automatically for every activity that is created or resumed; an activity already in front gets the tap in `onNewIntent` — call `setIntent(intent)` there.

### Fixed
- Action buttons now open the app (or the action's link) on Android 12 and later, where the system blocked them. Action callbacks, `getClickedAction()` and A/B click tracking work as before.
- Topic names with spaces, `/` or other special characters are sent correctly in `subscribeTopic()` / `unsubscribeTopic()`.
- `unregister()` now also detaches the signed-in user from this device on the server (as on iOS), so pushes to that user no longer target the device. `getUserId()` returns `null` afterwards.
- A notification tap that launched the app before `init()` ran is now handled once `init()` runs, so `getInitialMessage()` returns it.

## [0.1.18] - 2026-10-14

### Added
- `sendDiagnostics` (default `true`): the SDK sends counts of its own errors, by error code, and of crashes in SDK code with its next request. Counts only, no personal data.

### Changed
- Inside the Flutter or React Native SDK, requests also name the native SDK version.

## [0.1.17] - 2026-10-10

### Fixed
- A crash on Android 12+ when registration finished while the app was not in the foreground. The service now starts when the app is next opened.

## [0.1.16] - 2026-10-08

### Fixed
- A crash when the connection was closed while it was still opening, for example on a device with no internet.

## [0.1.15] - 2026-10-02

### Added
- Signed user tokens (optional): `tokenProvider` in `AbrovaPushConfig`, `AbrovaPush.setTokenProvider`, `setBlockingTokenProvider` and `setUserToken`. The token is sent as `x-user-token`, refreshed before it expires and retried once when the server reports it expired.
- `AbrovaPush.setAuthErrorListener` and `AbrovaPushCallback.onAuthError` for identity errors.

Without a token provider the SDK behaves exactly as before.

## [0.1.14] - 2026-09-29

### Changed
- Faster reconnects: retry delay now capped at 60 s (was 5 min) and the SDK never stops retrying while started.
- Keepalive lowered to 30 s so dropped connections are detected sooner.
- Reconnects right away when the network comes back or changes, the screen turns on, or the app comes to the foreground.
- Requires `ir.abrova:pn-protocol` 0.2.1.

### Added
- Support for additional server-provided connection endpoints with automatic failover.

## [0.1.13] - 2026-09-18

### Added
- Optional FCM add-on (`ir.abrova:abrova-push-fcm`). A message delivered over both paths is shown once.
- `installId` on register, so a reinstall no longer leaves a stale device behind.

## [0.1.12] - 2026-09-14

### Added
- SDK identity: the SDK reports its name and version (`AbrovaPush.SDK_VERSION`).
- `autoRefresh` (default `true`): keeps a registered device up to date on launch.

### Changed
- Delivery confirmations are sent once per message and retried on network errors.

### Fixed
- `clearUserId()` failing offline could leave the previous user attached to the device.
- README: topic methods are `subscribeTopic`/`unsubscribeTopic`; removed options that don't exist.

## [0.1.11] - 2026-09-08

### Added
- Delivery receipts. The SDK now confirms to the server that a notification actually reached the device, so delivery can be told apart from "accepted by the transport".

## [0.1.10] - 2026-08-23

### Added
- App build number captured alongside app version.

## [0.1.9] - 2026-08-23

### Added
- Device attributes captured automatically for segment filters.

## [0.1.8] - 2026-08-18

### Fixed
- App crashed on start on Android <14 (`foregroundServiceType 0x00000001 is not a subset of 0x40000000`). The 0.1.7 manifest declared only `specialUse` but the code still requested `dataSync` on older OS versions. Now Android <14 calls `startForeground` without a type flag.

## [0.1.7] - 2026-08-17

### Fixed
- App crashed at boot on Android 15+ (`ForegroundServiceStartNotAllowedException: FGS type dataSync not allowed to start from BOOT_COMPLETED`). Switched the foreground service to `specialUse`.
