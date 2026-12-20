# Device checks for build 36

[Overview](README.md) · [Memory design](docs/memory.md)

Use a non-sensitive screen. Change one option at a time and keep the app, content, orientation and starting position consistent between runs. The **⋯** menu is available between sessions.

## Mark a lapse during a call

1. Select **Context diagnostics → Log + Lost context button** and permit notifications. Start a regular call.
2. If Skydive suddenly loses the task, expand the ongoing notification and tap **Lost context**. Tapping the body of the notification ends the call.
3. Stop soon afterward. In **Session history → Copy latest**, compare the marker's window, revision, command count and frame age with nearby events. Check for another creation, link recovery or window change.

A marker records an observation. An unchanged window does not rule out lost context. A change alone cannot identify the cause. Command batches count groups of actions, and a voice conversation can have zero batches.

## Test continuity across calls

Follow the [two-call test](README.md#try-the-memory-experiment). The first regular call must save a new edit on this build. Capture its report before starting the second call.

| Report | What it tells you |
| --- | --- |
| `Memory matched rN` | A regular call matched the offered history ID, number and snapshot revision. |
| `Memory checkpoint offered rN` | The client prepared a compact offer. Look for a matching creation or an error. |
| `Memory checkpoint matched rN` | The service returned the expected history descriptor and revision. Check recall and subsequent saves separately. |
| `Local checkpoint preparation failed` | Inspect the age of the last save and whether a previous attempt consumed eligibility. Use a regular Start to establish a new identity. |
| `Memory unconfirmed` | Startup stopped before sharing. Check for missing or mismatched metadata. |
| `Memory update exceeded local limits` | Check the local state size, item count and diagnostic category. Preserve the report before clearing anything. |
| `Unsupported memory archive transfer` | The service requested an archive or attachment path the Android client cannot handle. |

**Test startup once** is separate. It compares a baseline, history only, empty snapshot only, or both fields. These probes connect to the service and may use credits. A successful probe stops before microphone or screen capture and cannot demonstrate a save.

## Check why a session stopped

**Session history** keeps the latest ten summaries. The foreground service records the first end signal it handles. Several signals can race.

| Event | Interpretation |
| --- | --- |
| Skydive requested hangup | A completed `computer.hangup` ended the call. In voice mode `computer.stop` only ends a turn. |
| Server closed the session | The server reported closure without a more specific reason. |
| Safety check | Read the recorded status if available. A stop does not establish which onscreen detail or request triggered it. |
| Joyride timer expired | The local session deadline fired. |
| Screen off, display sleeping, device inactive or locked | A display or lock check ended sharing. The app does not detect the hinge angle. |
| Android ended screen sharing | Android stopped the MediaProjection session. |
| Data channel closed or WebRTC failure | A transport event ended the call. |
| End reason unavailable | The app recorded a start without a closing event. |

**Session length** defaults to ten minutes. **Save as default** also affects widget and tile starts. **Start once** leaves that preference unchanged. Test screen-off with a finite limit first. Stop manually if the sharing indicator remains on after waking the device. Infinite removes the local deadline. It can continue consuming credits while the screen stays on.

## Check gestures

Turn on **Enable gesture diagnostics** before the call. Try scrolling the same long file in a native viewer and a browser. Note the first visible line before and after an upward swipe from the middle of the content. Compare with a finger swipe after ending the call.

| Message | Meaning |
|---|---|
| scroll / frame | A ready scroll reached the adapter. Age is based on the encoder timestamp and the system clock. |
| skip | A command was skipped before dispatch. Reasons include duplicate scroll, expired picture, revision change and busy adapter. |
| invalid_command | The adapter rejected the request. Check the preceding reason if present. |
| blocked | No eligible focused window, or the expected window generation or frame was unavailable. |
| drag g… | Native method, window generation and video dimensions. This includes scroll translated to a swipe. |
| px | Physical endpoints of a single-stroke swipe. Multi-part held gestures use separate callbacks. |
| Android accepted | The accessibility API accepted a stroke for dispatch. |
| completed / cancelled | Android's gesture callback and elapsed time from dispatch. Completion does not prove the app scrolled. |
| end / … | First observed end reason. Disabling gesture diagnostics leaves the independent session summaries available. |
| no scroll event in 1s | No matching accessibility event reached the client during that interval. This is inconclusive. |
| view scrolled | Android reported a scroll event in the targeted window within one second of a drag. Only the first matching event is shown. Events can come from another view in that window. A missing event is inconclusive. |
| stale_context | The adapter reported an interruption. Look at neighboring entries for the cause. |

**Gesture history → Copy all** copies the retained trace. A completed dispatch without visible movement warrants a look at gesture coordinates, nested scroll areas and the app's handling of the touch. A missing event alone is inconclusive.

## Check ink and captions

Ask for a red circle, a blue square and a caption. With the default timers the caption should expire after five seconds. Ask Skydive to erase only the circle, then move the square. Test the named color orange against `#FF8000` and a blue control.

To edit locally, choose **Show Edit/Clear toolbar**. Use **Edit**, **Next**, **Move**, **Delete** and **Done** for individual marks. **Clear** removes the whole overlay. Changing focus, changing geometry or ending a session can also clear marks.

**Experiments** lets you separately test shorter swipes near edges, clearing ink after a scroll event, and erasing part of a stroke. All three default to off. The scroll experiment can clear unrelated ink in the same window.

## Optional speed check

**Model speed → Start once** can request `sd-ultrafast` on an eligible account. Start with the shortest test. An absent, different or conflicting model report stops the test. A reported model name cannot establish throughput, account eligibility or billing. This choice is never saved.

On a Mac, `python3 scripts/check_skydive_speed.py` checks a local preference for the Fastest mapping. It prints a fixed verdict without sending the preference anywhere. A missing or stale cache is inconclusive.

## Reporting a result

Share the build number, device, app, expected behavior, observed behavior and the smallest relevant part of a report. Review timestamps, gesture coordinates and other context before sharing. Leave out account details, screen contents, raw protocol messages and saved tasks. Session summaries, gesture traces and task memory have separate clear controls.
