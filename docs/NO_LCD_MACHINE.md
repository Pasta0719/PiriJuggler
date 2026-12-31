# NO_LCD machine (液晶無し機)

New machine family added following the existing machine-addition shape
(SKILL_STOP skeleton): `MachineType.NO_LCD`, a dedicated `GameEngine`
(`NoLcdGame`), dedicated common reel control (`NoLcdReels` / `NoLcdRole` /
`NoLcdControl`), public presentation fields on the existing packets
(`NoLcdPresentation`), and the shared `SlotScreen` / world cabinet renderer
with machine-type branches. No new packet types, no config section (odds are
code constants in `NoLcdOdds`, like SKILL_STOP), no schema change
(machine-local state lives in `machine_state_json`).

## Play

- Aim the top row: left BAR, center RED7, right BLUE7. Slip (0-4, downward
  only) tells the role; follow the revealed role to collect it. First-stop
  aimed slips: left 0 watermelon/replay (a miss at 0 denies both = omen),
  1 bell/chance (ordinary miss outside the omen), 2 cherry, 3 middle
  cherry; center 0 bell/replay/ordinary miss, 1 watermelon (top row;
  follow with left BAR aimed at the middle row slipping 3 and right BLUE7
  aimed at the middle row slipping 0, collecting on the top line),
  2 cherry/chance, and an omen miss slips 3 (weak omen, STRONG_BAR on the top row) or 4
  (strong omen, STRONG_BAR in the middle); right 0 watermelon/replay,
  1 miss/chance, 2 cherry, 3 bell. The aimed slip is a hard constraint and
  every aimed first stop shows the drawn role with a follow sequence that
  collects it. Small roles keep their collectable slip in
  the omen, and a held bonus alone never changes the aimed slip (only the
  probabilistic weird-right slip shows it).
- Small roles (all settings): bell 6 medals 1/7.2, replay 1/7.3,
  cherry 2 medals 1/64 (left window), watermelon 5 medals 1/80,
  chance eye 1/320 (BAR / RED7 / BLUE7 diagonal, no payout),
  middle cherry 1/16384 (direct blue-7, one set held in total; normal spin,
  manual stops, left middle cherry).
- Omen 32 games: weak = BAR alignment entry, strong = STRONG_BAR entry.
  Entry triggers split 75% rare-role / 25% nazo: a rare role
  (cherry/watermelon/chance eye, internal role) can hold the entry for the
  next game, which then reverse-spins into the alignment, while a nazo
  entry reverse-spins on the lever that drew it. The held entry is
  internal state only (public phase stays NORMAL until the entry lever)
  and counts as an entitlement for leaving/expiry/restart/machine-type
  guards, so it is never silently dropped. Total entry rates are
  unchanged (weak 1/245, 1/227, 1/241, 1/220, 1/217, 1/200 by setting;
  strong 1/1200): free-lever draws are scaled for the lever a held entry
  occupies, keeping the unconditional per-lever rates and the mechanical
  payout exactly on the agreed table. Per rare role that is about 9.8%
  weak on setting 1 (0.75 x (1/245) / (1/32)) and about 2% strong.
  Middle cherry direct blue-7 is unchanged.
  Bonus is drawn at entry (weak 2%, strong 20%); each rare role draws an
  upgrade (setting-dependent weak, strong 15%) and the third rare role
  guarantees it. Announcement is a reverse-spin RED7 alignment inside the
  remaining omen games. An upgrade drawn on the final (32nd) omen game is
  decided at lever time and that game itself becomes the announcement spin,
  so the announcement never lands on a 33rd game and the remaining count is
  never extended. Reverse-spin announcements (omen entry
  BAR / STRONG_BAR, RED7 announcement, BLUE7 stock) stop automatically:
  all three reels snap simultaneously after 700 ms with no stop input
  (REVERSE_FAST profile: reverse at 42 symbols/s, 1.5x the normal
  28 symbols/s, flipping to full forward speed by 700 ms; the existing
  REVERSE_500MS premium profile of other machines is unchanged). Misses during the omen show double tenpai 20% and
  triple tenpai 5% (15% when the bonus is already held).
- AT: red-7 set 15 games net +10/game, continuation judge 5 games
  (hit a role to continue; continuation 74.3-75.3% by setting), blue-7 set
  30 games net +10/game with a 1/33 per-game stock draw shown as a
  reverse-spin BLUE7 alignment (automatic simultaneous stop). The blue-7 icon is lit only while a stock
  set remains behind the current set. When blue sets run out, play returns
  to the continuation judge.
- Statistics判定 (data lamp / period stats / bonus history / simulator,
  all the same): each red-7 set counts as one REG — the announcement set
  and every continuation-judge red set alike. Each blue-7 stock counts as
  one BIG when acquired — the initial set on blue entry (judge transition
  or middle-cherry direct) counts as one stock/BIG, and every stock drawn
  during a blue set adds one BIG; consuming a stocked set does not
  recount it. In-AT counts (continuation sets, blue stocks) record zero
  normal games in the bonus history interval, like a GOD-chain BIG;
  `current_games` still resets only when the whole AT ends. `bonus_type`
  carries the current/last判定 type through the AT and following judge
  (the BIG_* session states and spin `mode` remain the internal AT state
  family). BONUS_START carries the判定 at AT entry and at each
  judge-granted set, so client/spectator BGM follows the set type (red:
  reg_bgm, blue: bonus_start + big_bgm); a stock drawn inside a running
  blue set sends no BONUS_START. BONUS_END carries the last set's type.
  Payout, odds and mechanical payout are unchanged by this判定.
- Right-first stops during a bonus-held omen show an unrelated-looking slip
  75% of the time.
- Eye-stop judgement flash: a center-first stop that hits the RED7 top-row
  aim blinks the center reel background at landing, coloured by slip
  (1 green, 2 yellow, 3 red, 4 purple; 0 none). A right-first stop that
  hits the BLUE7 top-row aim and shows the weird slip blinks the right
  reel red. Left never flashes and an off-aim press never flashes. The
  server decides it from the internal context (`NoLcdControl.flashFor`)
  and sends only the colour name (`noLcdFlash`) on that reel's REEL_STOP,
  copied to the remote spectating stop packet; seated screen, world
  cabinet and spectators blink the same 360 ms window from the visual
  landing.
- Settings: odd settings hit less often but gain more per hit; even
  settings hit more often but gain less. Small-role rates and coin holding
  are setting-independent. Mechanical payout 98.0 / 99.9 / 102.0 / 105.9 /
  108.9 / 114.7 percent for settings 1-6 (see `NoLcdOdds`).

## Implementation notes / open points

- No stop hints are sent for this machine (`stopHints` / `nextStopHints`
  are always empty): the per-press stop table is a function of the internal
  context and would leak the drawn role, tenpai target, weird-right draw
  and held bonus before stopping. The client sends the press and animates
  from the REEL_STOP packet. Other machines keep their hints.
- Internal name `NO_LCD` is a placeholder chosen to avoid inventing a
  product name; it is persisted in the database, so renaming later needs a
  migration decision.
- AT payout is fixed per game (bet 3, payout 13 in sets, payout 5 in the
  judge) so the agreed net +10 / +2 holds exactly; AT small-role payout
  tables were not specified. Display roles in red/blue sets are fixed to
  bell and the bell alignment is guaranteed for every stop order and
  press position (the final stop may slide one extra symbol, slip 5, in
  about 1.6% of free-play games; earlier stops stay within four), so the
  display and the fixed payout never diverge. The blue-7 stock spin still
  shows the BLUE7 alignment; the judge shows bell on a hit and a miss
  otherwise. Middle-cherry direct entry also starts with the BLUE7
  set-entry alignment spin, and its left reel never slides more than
  four symbols (the middle cherry shows when the press can reach it).
- PIRI CHANCE lamp (`lamp_on` / public `lampOn`, copied into the remote
  spectating snapshot from the public state): the client blinks it only
  during the omen-entry reverse spin. Server-side it is 1 exactly while
  an omen is running with the bonus already held (default win at entry
  or an upgrade won during the omen) and 0 otherwise, so a fake omen
  shows blink-then-dark, a real omen blink-then-lit, an upgrade lights
  it on that game, and the announcement spin / AT / omen end turn it
  out. The blue-7 stock icon remains a separate indicator.
- Reverse-spin SPIN_START carries the post-transition public phase
  (`noLcdPhase` / `noLcdRemaining` / `noLcdBlueStockLamp` after the
  entry/announcement/set-entry transition), which the client's reverse
  trajectory correction keys off.
- Spectators see the same 700 ms reverse spin: the public state also
  carries `noLcdReverseStartMs` / `noLcdReverseEntry` /
  `noLcdReversePhase` for the latest reverse presentation, copied into
  the remote snapshot. A snapshot landing inside the window (new viewer
  or refresh) reconstructs the corrected trajectory and the entry blink
  from those fields instead of snapping to the aligned stops the
  finished transition already holds; a snapshot replacing a live
  spectator view inside the window inherits the in-flight trajectory.
- The omen entry spin itself is the reverse-spin alignment display; the
  32 omen games follow it. Announcement spins are completed in the lever
  transition (server-driven automatic stop, HyperDog AT_ENTRY_RED7
  precedent): SPIN_START carries no stop hints and the three automatic
  REEL_STOP packets share one 700 ms scheduled delay.
- Rare-role upgrade draws use the internal role even if the player misses
  the follow; payout still requires the display to collect the role.
- Changing a cabinet's machine type resets the suspended session's
  machine-local state (`machine_state_json` and bonus fields; credit and
  held medals are kept). Seating also drops other families' state keys,
  so a cabinet converted from HYPER_DOG no longer fails every save with
  `HYPER_DOG_STATE_MISMATCH`.
- Mobile remote play does not support NO_LCD yet.
- The data simulator supports NO_LCD (`NoLcdMachineDataSimulator`,
  same `/piri sim` shape as the other machines): the state machine
  mirrors NoLcdGame and draws come from NoLcdOdds. Stop play follows
  the SKILL_STOP precedent — skillPercent (default 80) of games use
  the best follow plan for the drawn role, the rest random presses —
  so the simulated payout stays near the agreed mechanical table.
- Symbol textures live in `textures/gui/no_lcd/symbols/`, based on the
  normal (non-GOD) symbols in the distributed mod JAR
  `assets/piri/textures/symbols/` (the attached JAR is authoritative
  where it differs from git). BAR / bell / replay are exact
  copies; cherry is the same photo with its background keyed out; RED7 is `seven.png` as-is (already red); watermelon reuses
  `piero.png`. BLUE7 is an edit of that RED7 (red hues shifted to blue,
  215 degrees) and STRONG_BAR is an edit of that BAR with a reddish
  tint. No generated artwork.
- Reverse announcement spins play `hyper_dog_cz_success` at spin start
  (instead of the lever sound) and `notice` when all reels stop
  together at 700 ms. The OGG was copied from the distributed mod JAR;
  other sounds reuse the existing set. The jingle is about 1.87 s and
  still loud at 700 ms, so the client fades it out over 550-700 ms and
  stops it, leaving the `notice` clear (HYPER_DOG playback unchanged).
- Stop hints are not sent for NO_LCD (they would leak the drawn role).
  The client sends the pressed index without a hint and starts a
  predictive slip-0 stop at the button edge, splicing to the
  authoritative stop when the REEL_STOP reply arrives. The pressed
  index is the nearest symbol position, so the eye-stop window is
  centred on the aim symbol visible in the top row (left BAR 5 /
  center RED7 12 / right BLUE7 19, half a symbol either side); floor
  would accept only the half before that centre. Other machines keep
  the hint-driven behaviour and floor pressed index.
- Reverse announcements have no trajectory jump: the aligned display is
  fixed per public phase (BAR / STRONG_BAR / RED7 / BLUE7), so the
  client back-computes the display start phase whose REVERSE_FAST
  trajectory ends exactly on the alignment at 700 ms and holds it there
  until the automatic REEL_STOP packets land. The server startPhase is
  unchanged; only the local display phase is corrected, in both the
  seated screen and the world cabinet view.
- No phase/remaining text is shown in the seated screen or the world
  cabinet view: this is a no-LCD machine, so omen/AT state is read from
  reel control, the PIRI CHANCE lamp, the blue-7 icon and the omen
  reel tint only.
- Phase reel tint: while an omen or the continuation judge is
  running every reel background carries a pale colour — pale blue in
  a weak omen, pale red in a strong omen, pale gold in the 5-game
  continuation judge — in the seated screen, the world cabinet and
  the spectator view alike; otherwise the ordinary reel background
  shows. It follows the displayed (held) phase, so it does not name
  the result during a reverse spin, stays on through the
  announcement / continuation spin until it lands, and clears when
  the phase ends. The eye-stop judgement flash blinks on top of the
  tint so the slip colour stays readable. No remaining-games count
  is shown for the judge: the gold tint alone marks the 5 games.
- The PIRI CHANCE lamp is shown on NO_LCD too (seated screen and world
  cabinet). It blinks (100 ms toggle) only during the 700 ms
  reverse-spin omen entry; afterwards it follows the server lamp state
  steadily — lit while a bonus is held during the omen, off otherwise.
  It does not blink during the omen, and the RED7 announcement / BLUE7
  stock reverse spins do not blink. The client identifies the entry
  spin as the only reverse spin starting from the NORMAL phase, so it
  does not depend on whether SPIN_START carries the pre- or
  post-transition phase.
- The cherry symbol is the normal-machine chili photo with the foliage
  background keyed out to transparency (red-pepper pixels kept, edited
  only, no generated artwork), so no opaque rectangle shows. All other
  NO_LCD symbols already had transparent backgrounds.
