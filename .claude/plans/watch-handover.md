# Handover: the watch runs the loop and drives the pump

**Status (2026-11-27): plan revised after Trio on Watch. Steps 1 to 9 are built in one pass, without a test
gate between them; the user tests the whole thing in a safe setup (in vitro first). Nothing here is
confirmed as working until the user has tested it. Built, compiled (phone, watch, iOS, desktop) and unit
tested where it can be:**

- Loan core (`core/interfaces/.../handover/`): `PhoneLoanMachine`, `WatchLoanMachine`, states, messages in
  `EventData`, file formats (`LoanFiles`), `PumpOwnership`, `PumpHandover`, `PhoneLoan`. `LoanMachineTest` and
  `LoanMachineSearchTest` (3 million states over lost, repeated and reordered messages; it found three real holes,
  all fixed: grant rejections now carry the epoch, slow steps carry their epoch, a watch never rejects its own
  loan's grant).
- Phone gate: command queue (`add` and `pickup`), loop, keep alive, profile set. `PhonePumpOwnership`,
  `FileLoanStateStore` (atomic file), iOS and desktop have no loans (`NoLoanStateStore`, `NoPhoneLoan`).
- Pump adapters: `MedtrumHandover` (history read again at each take; another controller = a temp basal this
  device did not set), `DashHandover` and `O5Handover` (lent-away mark in the pod state, `SharedBleManager`
  refuses sessions while lent, `OmnipodLoanGuard`: a resynchronization nobody expected = another controller;
  O5 registration decrypted for the hand off and encrypted again on the other device).
- Phone: `PhoneLoanCoordinator` (grant with resend, records merge by `LoanRecordMerger`, hand back, Take Back
  with the audit, alerts, a stale watch told again), overview banner `PhoneLoanBanner` (Start, the watch's
  status, Take back pump, audit notice).
- Watch: `WatchLoan` (machine runner, start checks, grant checks, ping before End, resume check), engine
  `EngineLoanHost` (record batches, hand back, alarms, other controller), `WatchPumpOwnership`, `LoanAlarms`
  (not looping 20 to 120 min, can't reach pump, battery, stopped), `LoanWatchActivity`, the engine answers the
  watch's own screens with the phone's `DataHandlerMobile` (loopback), closed loop with SMB, temp basals 30
  minutes at most. The phone sends its own sensor readings during a loan (`LoanPhoneReading`); the engine uses
  one when its own of that time has not come a minute later.

Known gaps and things to check first:
- `EngineStartTest` does not run on the Mac: Robolectric can not load the bundled SQLite of the database
  (`no sqliteJni in java.library.path`). The engine start path is compiled, not tested. Run it on Windows.
- Medtrum: a bolus of another controller is not found, only its temp basals. No audit for Medtrum (no counter);
  the patch history is read again instead.
- The record merge changes a temp target only by ending it early or deleting it; a pump record the watch
  deleted is not deleted on the phone.
- On the device: the loopback (watch faces and bolus screens with the engine), the O5 registration on the
  watch's Keystore, a pod's resynchronization after a Take Back, alarms with the screen off.

Reference: Trio on Watch (`dnzxy/Trio`, branch `feat/trio-on-watch`, docs in `docs/trio-on-watch/`). The
same feature for Trio, tested by the user on hardware with Medtrum, Omnipod Dash and Omnipod 5. We take
its design, not its code (Swift on watchOS, here Kotlin on Wear OS).

## Goal

The watch takes the running pump and the loop from the phone, reads the Dexcom G7 itself (direct to
watch, done), runs the same AAPS engine as the phone and doses in closed loop, with SMB. The phone can be
off, at home or out of range. When the phone is back, End on the watch gives everything back. If the watch
is lost or dead, Take Back on the phone takes the pump back. Never two controllers for one pump.

## Decisions

### User, 2026-10-16

| # | Question | Decision |
|---|---|---|
| 1 | Engine on the watch | The full AAPS engine (algorithm, IOB/COB, constraints, profile, pump driver), not a new loop. Port Watch-APS's approach. |
| 2 | Pumps | Omnipod Dash, Omnipod 5, Medtrum. CGM: Dexcom G7 (direct to watch). |
| 3 | Pump setup on the watch | **Never.** No pairing, activation, priming, cannula, deactivation or patch change on the watch. |
| 6 | Testing | The user has all three pumps and tests them all. |
| 7 | Watch-APS | tim2000s agrees to us building on his work. |

### User, 2026-10-29

| # | Question | Decision |
|---|---|---|
| 10 | Waking the engine | The G7 reading wakes the engine. A fallback alarm runs the keep alive's work when no reading came for 7 minutes, then every 5 minutes. No WorkManager keep alive on the watch. |
| 11 | Files between phone and watch | Own folder `handover` next to `exports` in the AAPS folder. |

### User, 2026-11-27 (after Trio on Watch)

| # | Question | Decision |
|---|---|---|
| 12 | Process | Build all steps in one pass. No hardware test gate between steps. The user tests in a safe setup. The safety parts of the design stay in the code. |
| 13 | Loop modes on the watch | **Closed loop with SMB from the start.** No staged open loop / LGS rollout. `WatchEngineSafetyPlugin` no longer forces LGS. Replaces decision 8. |
| 14 | Temp basal length | Every temp basal from the watch is 30 minutes or less (kept from 2026-10-29). A dead watch means scheduled basal within 30 minutes. |
| 15 | Omnipod 5 | `upstream/o5` is merged into this branch, so all three pumps are built. |
| 16 | Records during a loan | The watch sends its records to the phone while the phone is in reach, in batches. The phone stores them, so Nightscout gets them from the phone. The watch itself never talks to Nightscout. Replaces decision 5. |
| 17 | Start | From the watch or from the phone. Both run the same checks. Replaces decision 4. |
| 18 | Presets on the watch | During a loan the watch may start and stop temp target and profile switch presets. |
| 19 | Notifications on the watch | Not looping, can't reach the pump, pump alarms, G7 alarms, battery. Replaces decision 9. |

## Words (fixed, for UI strings)

| Concept | Text | Not |
|---|---|---|
| The feature | "AAPS on watch" | "handover", "loan", "lend" |
| Watch holds the pump | Watch: "Your watch is in control". Phone: "The watch is in control" | "owner", "master" |
| Start | "Start AAPS on watch" | "Take over" |
| End (on the watch, phone in reach) | "End AAPS on watch" | "Hand back" |
| Take Back (on the phone, watch not in reach) | "Take back pump" | "Force", "Emergency" |
| Watch stopped | "AAPS on watch stopped" | "Error" |
| Pump | "patch" for Medtrum, "pod" for Dash and O5, "pump" in shared texts | |

In code and logs the words stay technical: loan, epoch, grant, hand-back, take back.

## Design

### 1. Loan state machine (shared, pure)

One pure function decides every transition on both devices:
`LoanMachine.decide(state, event) -> Decision(state, effects)`. No IO. Each device saves its new state
**before** it runs the effects.

- Phone states: `Home(epoch)`, `Lending(epoch, requestId)`, `Lent(epoch)`, `TakingBack(epoch)`.
- Watch states: `Idle`, `Requesting(requestId)`, `Holding(epoch)`, `Returning(epoch)`,
  `Stopped(epoch, reason)`.
- **Who may command the pump:** only phone `Home` and watch `Holding` with the current epoch. Every other
  state means nobody commands it. The pump then runs its last temp basal (30 minutes at most from the
  watch) and then the scheduled basal.
- **Release before take.** The phone saves `Lending`, cancels the running temp basal, releases the pump
  session, and only then sends the grant. The watch saves `Holding` and only then takes the session.
- **No automatic take over.** A timeout gives a message to the user, never the pump. Exception, as Trio:
  when the watch says it never got the grant (matching request id), the phone takes the pump back at once.
- Messages are versioned and carry `protocolVersion`, `epoch`, `messageId`, `sentAt`. Receivers drop
  messages they have seen (by id) and control messages of an older epoch. Record batches of an older
  epoch are still merged (by record id).
- Stop and revoke use a small envelope that every version can read.

### 2. Phone gate (three layers)

1. **Code:** `PumpOwnership.phoneMayCommandPump` from the saved loan state. Fails closed: if the state can
   not be read, the answer is no. Checked by the command queue (every pump command), the loop, the
   keep alive's pump reads, and the remote paths (automation, SMS, Nightscout remote commands, watch
   remote bolus).
2. **UI:** pump screens and pump actions on the phone are disabled with a reason while the phone is not
   `Home`.
3. **Driver:** each pump driver refuses to connect while its session is released (Medtrum done).

### 3. Pump adapters (one per pump)

Each driver gets a small `PumpHandover` adapter:
- `canRelease()`: no bolus running, no unconfirmed command, delivery certain, status fresh.
- `exportSession()` / `importSession()`.
- `release()` / `take()`.
- `deliveredUnits()` for the audit.
- **Stale controller:** after the other side has used the pump, refuse every command that adds insulin
  and report it, so the loan becomes `Stopped`.

| | Dash | Omnipod 5 | Medtrum |
|---|---|---|---|
| Session | `PodState` (LTK, EAP-AKA sequence numbers, pod state) | `PodState` plus `RegistrationData` (encrypted with the phone's Keystore key: decrypt on the phone, send over the encrypted data layer, encrypt again on the watch) | all `Medtrum*NonKey` values (serial, session token, state, history sequence numbers, patch id) |
| Stale controller sign | A sequence number resync that this device did not cause. Today the driver accepts it silently and retries: this must change. **New AAPS code, not covered by the Trio tests.** | As Dash. The Keystore re-wrap is **new AAPS code, not covered by the Trio tests.** | A temp basal or bolus in the patch history that this device did not start. A shared patch always runs a temp basal (at the scheduled rate when nothing else runs), so the other side has something to find (Trio method). |
| Records back after a lost watch | Odometer audit only (a pod has no history to read) | As Dash | Patch history read again from the sequence at release, plus the audit |

Medtrum fixes from the Trio work (MedtrumKit): a new patch starts its record count afresh; an
unanswered temp basal or bolus makes delivery uncertain until the next status read and blocks a
release; the idle drop never cuts a write that waits for its answer.

### 4. Grant (phone to watch)

The snapshot as built (database copy with `VACUUM INTO`, cut down in SQL; exportable settings; pump
session; pump identity), plus:
- the request id, the epoch, and an expiry (phone time + 60 s);
- the app version and the database version; the phone's clock and time zone;
- size and SHA-256 of the zip;
- sent again when the watch comes back in reach, until it expires;
- the watch refuses it when it is not `Requesting` with the same request id, when it expired, when a
  version differs, or when the clock is more than 60 s off.

### 5. Records (watch to phone)

- While in reach the watch sends batches: boluses, finished temp basals, carbs, glucose readings, temp
  targets, profile switches, running modes, TDD rows, therapy events. Each with its id. A running temp
  basal is sent once it ends.
- The phone stores one batch at a time, by id (nothing twice), through the same transactions it uses
  for other synced records, then acks. The watch resends until acked.
- Hand-back carries everything not yet acked.
- The phone drops its cached TDD rows of the loan days and calculates them again from the complete
  records.
- The phone does not upload its own stale IOB or loop status to Nightscout during a loan.

### 6. Take Back (phone, user tap, watch not in reach)

1. Confirmation with text for the case (watch off or lost; watch never confirmed the start).
2. Save `TakingBack(epoch + 1)`, take the session, cancel the temp basal, read the delivered units.
3. **Audit:** expected insulin = scheduled basal + booked temp basals + booked boluses since the release.
   More delivered than expected by over one pulse + 0.15 U: book the excess as a tagged bolus (IOB errs
   high) and show a notice. Recalculated when late watch records arrive. Pod faulted or counter lower:
   book nothing, alert.
4. Medtrum: read the patch history again from the sequence at release first.
5. Save `Home(epoch + 1)` and loop.

The watch, if alive, sees the higher epoch or the stale controller sign and stops.

### 7. Watch loop

- Cycle on each G7 reading (fallback alarm, decision 10).
- Guards as on the phone: at least 3 readings in the last hour, the latest 12 minutes old at most, pump
  not suspended, no cycle while a bolus runs (and that does not count as a failed loop).
- Read the pump status first. No catch-up dosing.
- If the watch's own reading is missing for a minute and the phone sent one, use the phone's (logged).
- Connect to the pump only for a cycle or a command; drop the link when idle.
- Restart (crash, reboot): resume `Holding` only within 6 h of the last cycle and when the pump shows no
  other controller. Otherwise `Stopped` and an alarm.

### 8. Alarms

- Watch: "not looping" at 20, 40, 60, 80, 100 and 120 minutes after the last good cycle, set ahead with
  exact alarms and moved on by each good cycle. "Can't reach your pump" after 5 minutes without pump
  contact. Battery below 20 % (warning) and 10 % (alarm). Start refused below 30 %. Pump alarms and G7
  alarms from the engine.
- Phone: "No updates from the watch" when no batch came for 30 minutes during a loan.
- Every state where nobody may dose has a "not looping" alarm set on at least one device (test).

### 9. Watch UI

- In-control indicator (symbol and word) on the main screen, watch face complication and tile.
- Start screen with facts: pump time left, reservoir, sensor time left, active temp target or profile
  switch, and that Nightscout and the phone's remote commands pause.
- End with a confirmation; keeps trying for 25 s.
- Status page with tiles: loop (count of loops since the start out of possible), sensor (count), pump
  (reservoir, last contact), temp basal. Tap on loop shows the last result and its reason.
- Bolus, wizard and carbs go to the engine on the watch, not to the phone (Watch-APS
  `LoopbackTransport`). Bolus stages in words: sent, started, delivering, finished, cancelled, failed,
  uncertain (no retry).
- Temp target and profile switch presets (decision 18). No pump setup (decision 3).

### 10. Phone UI

- Overview: "The watch is in control" instead of the loop status; predictions hidden; pump actions,
  loop actions and treatments disabled with a reason.
- Take Back with the confirmation per case; audit notice.
- The watch's readings, loop time and IOB from the batches.
- Start from the phone: asks the watch, which runs the same checks as its own Start.

## Build order

1. Base: merge `upstream/o5`; Medtrum fixes from the Trio work.
2. Loan core (state machine, messages, saved state, tests).
3. Phone gate.
4. Pump adapters: Medtrum, Dash, O5.
5. Grant and records, hand-back, Take Back with the audit, TDD.
6. Watch loop: closed loop with SMB, guards, fallback reading, resume.
7. Alarms.
8. Watch UI.
9. Phone UI.
10. User test round, per pump (below).

Unit tests come with each step. No step waits for a hardware test.

## Test round (user, safe setup)

Per pump, in vitro first (pod with water, spare patch):
- Start from the watch and from the phone; End; Take Back with the watch alive and with it off.
- App killed during a bolus on each device; out of range during a command; watch reboot.
- Pump fault and sensor end during a loan.
- A 24 h run with the screen off: loop count, battery.
- Check first the parts that are new AAPS code: the Dash and O5 resync rule, the O5 Keystore re-wrap,
  the AAPS record merge and the audit.

## Done before 2026-11-27 (kept)

- G7 direct to watch. Medtrum session move to the watch and back (T1 passed 2026-10-17).
- Engine on the watch from the snapshot (`:wear:engine`, `EngineGraph` in its own `AppScope`, companion in
  `WearScope`). First loop results 2026-10-28, DynISF with 7 of 7 days.
- Medtrum transport refuses every connect while the session is away (`MovedAwaySessionTest`).
- The engine's own Medtrum driver takes the session (tested with the patch 2026-10-29), pump identity in
  the snapshot (tested 2026-10-30), phone reads the patch history again at take in.
- One supervised zero temp basal from the watch and its cancel (tested 2026-10-30).
- `WatchEngineSafetyPlugin` limits temp basals to 30 minutes.
- Keep alive work in `KeepAliveCheck`, run by the watch's `EngineKeepAlive` (G7 reading, start, fallback
  alarm).

## Background (kept)

### What Watch-APS gives us

Watch-APS (`/Volumes/Code/Code/AndroidAPS/Watch-APS`) runs the whole AAPS engine on a watch with no phone
(Dash, Medtrum, Dexcom ONE+). It is AAPS 3.4.2.2 with Dagger, so it is ported, not merged. Pieces to port:
`SingleControllerPlugin`, `LoopbackTransport` / `LocalDataLayerHelper`, `WatchSensorWatchdog`. Faults
found there, to check: command queue stuck after a pod stalls in activation, Room `blockingGet` inside a
transaction deadlocking on the watch's smaller pool, a watch bolus delivered twice through
`EventWearToMobile` forwarding.

### Record boundaries (AAPS assumes one pump)

From Watch-APS `WatchHistoryImport`. The merge must treat a temp basal that starts inside another as ending
it (correct when real, wrong when copied twice), let the newest profile switch win, never let the loop
take the other device's reading as current, and keep identities so nothing is added twice.

### Total daily dose

Dynamic ISF needs 7 complete days (`TddCalculator.calculate(7, allowMissingDays = false)`). A day
calculated from part of its data is cached and looks complete. So: at the grant the cached TDD rows of 7
days plus 24 h + DIA of raw records go along, imported before the first loop; at hand-back every
treatment comes back, and the phone drops the cached rows of the loan days and calculates them again.
The phone runs no loop during a loan, so it caches no TDD for those days.

### Facts found on the watch

- WorkManager is held back while the watch is idle with the screen off (13 to 29 minutes late).
- The patch stamps its records about 2 seconds ahead of the watch; checks after a command wait 5 seconds.
- Battery: about 1.4 % per hour for engine, G7 and companion; 2.8 % with the patch (short sample).
- A message over the data layer holds about 100 KB; the snapshot and the log go as files over a channel.
