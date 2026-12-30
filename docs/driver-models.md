# Driver models and reference checks

The sample configuration uses `IDM` and `AHMED`. Set `CAR_FOLLOWING_MODEL`
and `LANE_CHANGING_MODEL` independently in the run's `data/Data.properties`.
Save that file with the seed, step size and simulator revision. Older files
retain their explicit values when the simulator is upgraded.

## AHMED lane changing

`AHMED` uses the gap acceptance, nosing and yielding rules of MITSIM, MIT's
microscopic traffic simulator, from section 3.9.4 of
[Yang's 1997 thesis](https://dspace.mit.edu/handle/1721.1/10360).
The name is historical. Ahmed's 1999 thesis describes a different,
probabilistic model.

A driver changes lanes when both bumper gaps in the target lane are at least
as large as these critical gaps:

```text
lead gap = max(g, g + f * (b1 * v     + b2 * (v - v_lead)))
lag gap  = max(g, g + f * (b1 * v_lag + b2 * (v_lag - v)))
```

Here `v` is the speed of the driver who wants to change, in m/s. For an
optional change, `f` is 1. For a required change, `f = 1 - exp(-MLCgamma * x²)`,
where `x` is the distance left on the road in metres. Drivers therefore
accept smaller gaps close to the junction.

| Value | Optional change | Required change | Sample value | MITSIM |
| --- | --- | --- | --- | --- |
| `g` for the lead gap | `minLeadDLC` | `MIN_LEAD` | 0.9144 m | 3 ft |
| `g` for the lag gap | `minLagDLC` | `MIN_LAG` | 1.524 m | 5 ft |
| `b1`, `b2` for the lead gap | `betaLeadDLC01`, `betaLeadDLC02` | `betaLeadMLC01`, `betaLeadMLC02` | 0.05 s, 0.15 s | same |
| `b1`, `b2` for the lag gap | `betaLagDLC01`, `betaLagDLC02` | `betaLagMLC01`, `betaLagMLC02` | 0.15 s, 0.40 s | same |
| Distance term | none | `MLCgamma` | 2.691e-4 per m² | 2.5e-5 per ft² |

A driver who needs to change but finds no gap starts nosing once less than
`critDisFraction` of the road is left, or less than the
[room for a lane change](#short-roads). The nosing driver follows the leader
in the target lane as well as its own leader. The follower in that lane yields:
it treats the nosing vehicle as an additional leader. For this, neither driver
brakes harder than MITSIM's normal rate: 2.38 m/s² up to 6.1 m/s, 2.04 m/s² up
to 12.2 m/s and 1.46 m/s² above that. Both still brake as hard as their own
leader requires.

The follower yields only while nosing is feasible. MITSIM decides this from the
speeds. METS-R uses the positions, because a vehicle in the wrong lane has to
stop before the junction: with normal braking, the follower must be able to stop
far enough behind the last point where the nosing vehicle can still merge. Far
enough means the lag gap `MIN_LAG` that the nosing driver will accept there. A
smaller gap would leave both waiting. Otherwise the follower passes first.

Two neighbors may each need the other's lane. The thesis does not say which of
them noses and which one yields. METS-R settles this for both models, as
described under [Exchanging lanes](#exchanging-lanes).

METS-R uses [its own rules](configuration.md) to decide when a driver looks
for a gap. It leaves out MITSIM's probabilities of attempting a required change
and of nosing, the speed comparison behind an optional change, and the random
term in the critical gaps, for which the thesis lists no value.

## LC2013 lane changing

The implementation follows the decision hierarchy described by
[Erdmann](https://elib.dlr.de/102254/1/Springer-SUMOs_Lane_changing_model.pdf)
and the [SUMO implementation](https://github.com/eclipse-sumo/sumo/blob/main/src/microsim/lcmodels/MSLCM_LC2013.cpp).
In a right-hand traffic network, lane 0 is the rightmost lane. Increasing
the index moves left.

1. **Strategic.** The driver looks along legal lane connections on the route.
   `LC2013_STRATEGIC_LOOKAHEAD` bounds this search in metres. The driver prefers
   the nearest lane among those with the longest uninterrupted continuation.
   A required exit or controller-selected receiving lane takes precedence.
   The driver estimates how much distance each lane change will need from
   recent speed, `LC2013_LOOKAHEAD_TIME` in seconds, the strategic factor and
   two vehicle lengths including gaps. The leftward multiplier applies to
   the speed term. For a 5 m car at 10 m/s with a 2.5 m gap, the default
   one-lane distance is 115 m rightward or 215 m leftward. A queue in the
   desired lane reduces usable distance. Negative `LC2013_STRATEGIC_PARAM`
   disables the strategic incentive. The physical junction constraints remain.
2. **Cooperative.** A blocked driver may ask a follower to make space when
   braking can actually create the required clearance. A driver that must merge
   behind an adjacent vehicle can slow down. For a pair trying to exchange
   lanes, [a reservation](#exchanging-lanes) decides who goes first.
3. **Speed gain.** Each direction accumulates relative speed advantage over
   simulated time. A short-lived advantage can decay before it triggers a
   maneuver. The left threshold is `LC2013_SPEED_GAIN_THRESHOLD` divided by
   `LC2013_SPEED_GAIN_PARAM`. The right threshold divides this again by
   `LC2013_SPEED_GAIN_RIGHT`. A nonpositive speed gain parameter disables
   this incentive. A nonpositive right factor disables it on the right.
4. **Keep right.** The driver accumulates time based on the distance available
   at full speed, including space to slow behind another vehicle. Set
   `LC2013_KEEP_RIGHT_PARAM = 0` to disable this incentive.

An optional change away from the best continuation must leave room for
both the outward maneuver and the return, including any other lanes still
to cross. This matters when two adjacent lanes both continue to the same
junction but the later turn requires a third lane. A speed gain can still
justify a temporary pass when there is room.

METS-R executes a maneuver over time and reserves space on both lanes.
It uses its own lane permissions, junction controls, route assignments
and gap checks. The incentive model does not reproduce every SUMO traffic
rule, car-following interaction or negotiation between vehicles.
The model saves speed-gain, keep-right and recent-speed memory in snapshots.
Older snapshots start with empty memory.

## Moving between the lanes

Both models only decide when a change starts. The vehicle then moves across
at `LANE_CHANGE_LATERAL_SPEED`, for at least `LANE_CHANGE_MIN_DURATION`
seconds, and only while it drives forward. A full change needs the length of
an S-curve with a turning radius of one vehicle length. That is about 8 m for
a 5.5 m car and a 3.5 m lane, so with the sample settings this car takes
longer than usual only below about 2.3 m/s.

- Near a junction, the nearest vehicle in the other lane can be on another
  road. Both models check the same gaps to it as to a vehicle on this road:
  - A vehicle that has just left counts as the leader, whichever exit it takes.
    Its body can still be on this road.
  - The next vehicles to enter the lane count as followers. On each path through
    the junction this is the first vehicle, or if the path is empty, the first
    one in the lane before it, provided it is going to take this path. The
    search does not go back any further.

  A follower on another road only knows where its leader was at the start of
  the step. The gap must therefore also be at least the distance that the
  follower covers in one step. Vehicles on other roads are not asked to yield.
- A vehicle that stops halfway waits there at its angle and occupies both
  lanes.
- A vehicle that is short of road slows down, so that the changes its route
  still needs fit into the road that is left. On a very short road it
  therefore steers more sharply than the S-curve.
- A vehicle in a lane that does not lead to its next road
  [slows down](#approaching-the-last-merging-point) and stops
  `NO_LANECHANGING_LENGTH` (2.5 m) plus 0.1 m before the junction. It waits
  there for a gap. If none comes within `MAX_ROAD_TRAVERSAL_PATIENCE`, it takes
  [another route](input-output.md#aggregate-reports) through an exit of its own
  lane.
- Within 1 m of the end of its lane, a vehicle no longer starts a change. If
  the lane does not lead to its next road, it takes another route from there.

SUMO has a similar option, `lcMaxSpeedLatStanding = 0`. In SUMO 1.18, a change
that has started still continues at 0.5 m/s while the vehicle stands.

### Approaching the last merging point

A lane change takes time, so a vehicle that still needs one has to slow down as it
gets closer to its last merging point, 2.6 m before the junction. With `T` seconds
for all changes still needed, it keeps at least this distance `x` to that point:

```text
x = v * T                      up to v = b * T
x = b * T² / 2 + v² / (2 * b)  at higher speeds
```

The second line starts braking earlier, so that the vehicle needs only about
`b` = 2.04 m/s², MITSIM's normal rate at medium speed. A car at 11 m/s that needs one
lane change of 3.5 s starts to brake about 45 m before the junction. Close to the
point it rolls on at up to 2.6 m / `T`, and stops there if it still finds no gap.

The vehicle also looks at the next road of its route. If it needs other lanes there and
that road is short, it slows down before entering, so that it can keep to the same rule.

During a lane change, the speed is limited to what lets the change end in time. A
vehicle that is still too fast, for example because several short roads follow each
other, brakes as hard as its car-following model allows and steers faster than normal.
Accelerations from an external controller are not limited in these ways, but the vehicle
still cannot pass the last merging point in the wrong lane.

The reported speed always follows from the distance driven. If a step has to be cut
short, at a stationary vehicle or at the last merging point, the speed drops with it.
Earlier versions held a vehicle for single steps while it still reported several
metres per second.

### Exchanging lanes

Two neighbors can each need the lane that the other one is in. In every step,
before any driver decides, METS-R looks for such pairs and settles who goes first:

1. The vehicle in front goes first, or the one with the lower ID if they are
   level. The one behind goes first only if that is the only order that fits,
   as for a car just behind a bus.
2. The other vehicle waits far enough back that the first one can drive up to its
   last merging point (2.6 m before the junction) and still find the gap that it
   accepts. This takes the length of the first vehicle and that gap, which is
   `MIN_LAG` for `AHMED`. For `LC2013` it is the larger of `KRAUSS_MIN_GAP` and
   `LC2013_MIN_GAP_LAT`, divided by the assertiveness.
3. An order fits if the waiting vehicle can still stop there with the normal
   braking rate given for `AHMED`. If neither order fits, full braking counts too.

With the sample settings, two 5.5 m cars side by side need about 10 m (`AHMED`)
or 11 m (`LC2013`) to the junction. With `MIN_LAG = 5`, as in older
configuration files, `AHMED` needs about 13 m.

If neither order fits even then, the exchange has become impossible, because vehicles only
drive forward. One of the two gives up its lane change in the same step, without waiting:

- If the lane of one of them also leads to its next road, that vehicle stays in it. Its
  route remains the same.
- Otherwise the one that would go first takes another route through an exit of its own
  lane. If it finds none, the other one does.
- If neither finds one, they wait for `MAX_ROAD_TRAVERSAL_PATIENCE`.

A red light, a queue or a full road ahead does not cause such a detour. They hold
vehicles up without taking away the space for an exchange.

### Short roads

Two vehicles side by side can exchange lanes only after one of them has moved
ahead by its length and a gap. METS-R therefore counts on
2 × (vehicle length + `NO_LANECHANGING_LENGTH`) of road for each lane change,
the distance that SUMO uses at standstill. That is 16 m for a 5.5 m car. Where
the road is shorter, both models avoid lane changes:

- If the route needs another lane soon, the driver changes on a road with enough
  room, before or after the short one. This comes before making as few changes
  as possible.
- `AHMED` prepares earlier still. A driver who enters a road with less than
  2 × (2.6 m + `v` × `T`) of room has to look for a gap at once, where `v` is the
  speed limit and `T` the duration of a lane change. That is 82 m at 11 m/s and
  3.5 s. The lane choice also counts the changes needed after such roads, up to
  the first road with more room. When a vehicle crosses into a road, the longest
  queue on each road ahead is subtracted from its room. The driver takes the lane
  with the fewest changes in total and makes them as early as possible. If the
  next road has too little room, required changes start as soon as the vehicle
  enters the current one. The accepted gaps stay the same. These rules come from
  METS-R, not from the thesis.
- A vehicle that departs on a short road leaves a lane free if another vehicle on
  that road still has to change into it.
- With `AHMED`, a vehicle that arrives at a short road waits at the stop line while
  another vehicle on that road still has to change into its lane and has at least
  1 m left to do so. The other one may have come from a road with a single lane,
  where it could not prepare. In dense traffic it would otherwise find no gap.

Some networks still force a change on a short road. Whether two vehicles can
[exchange lanes](#exchanging-lanes) there depends only on the road that is left.

## Car following

All following gaps here are distances between bumpers, in metres. The
movement step, vehicle limits, grade and junction constraints remain part
of METS-R. The comparisons below concern native driving on a level road.

| Model | Decision and interpretation |
| --- | --- |
| `HERMAN` | Between `H_LOWER` and `H_UPPER` the driver uses a [Gazis–Herman–Rothery response](https://link.springer.com/article/10.1007/s13676-014-0045-5) with separate coefficients for acceleration and braking. The headway regimes come from MITSIM ([Yang 1997](https://dspace.mit.edu/handle/1721.1/10360), pages 62–63). METS-R uses the current stimulus without an explicit reaction delay and applies a [predictive stopping constraint](#predictive-stopping-for-herman) in all three regimes. |
| `KRAUSS` | [Ballistic safe speed](https://github.com/eclipse-sumo/sumo/blob/v1_18_0/src/microsim/cfmodels/MSCFModel.cpp#L784-L906) uses the gap after subtracting `KRAUSS_MIN_GAP`, the leader's stopping distance and the follower's headway. [Driver imperfection](https://github.com/eclipse-sumo/sumo/blob/v1_18_0/src/microsim/cfmodels/MSCFModel_Krauss.cpp#L63-L142) is sampled once per action interval. Safety limits still apply every tick. A positive interval in seconds rounds to a whole number of simulation steps. The effective headway is at least the configured interval and simulation step. |
| `IDM` | The [Intelligent Driver Model](https://github.com/eclipse-sumo/sumo/blob/v1_18_0/src/microsim/cfmodels/MSCFModel_IDM.cpp#L168-L211) uses desired headway, speed difference and physical spacing. `IDM_DELTA` governs free acceleration and `IDM_STEPPING` selects the integration substep. The vehicle's brake limit, 4 m/s² by default, bounds extreme requests. SUMO allows 9 m/s² in an emergency. |
| `WIEDEMANN74` | [Perception thresholds](https://github.com/eclipse-sumo/sumo/blob/main/src/microsim/cfmodels/MSCFModel_Wiedemann.cpp#L130-L172) distinguish closing, following, opening and emergency behavior. METS-R samples AX and the BX driver factor once per vehicle. Its following band reaches `WIEDEMANN74_FOLLOWING_DISTANCE_FACTOR` × BX, which is 1.1 in the sample configuration and 1.5 in SUMO. |
| `WIEDEMANN99` | [CC0 through CC7](https://github.com/eclipse-sumo/sumo/blob/main/src/microsim/cfmodels/MSCFModel_W99.cpp#L71-L163) govern following distance, approach and speed perception. The CC6 term is `CC6 * gap² / 10000`. CC8 and CC9 are acceleration endpoints at 0 and 80 km/h in METS-R. Drivers start to brake for slower traffic at the published approach distance. A slowing queue converges toward CC0. |

Both Wiedemann models sample driver factors locally. METS-R adds a collision
limit that acts when the thresholds would brake too late. It reacts within
one simulation step, so it does not set the normal following gap. A positive
`WIEDEMANN_JERK_LIMIT` smooths acceleration and is off in the sample
configuration. The models are adaptations. No Vissim equivalence has been
established.

### Predictive stopping for HERMAN

**Why the check is needed.** Above `H_UPPER`, HERMAN requests free-flow
acceleration. At 30 m/s the sample threshold of 1.36 s puts a stopped queue
in the following regime only within 40.8 m. Braking at the vehicle's maximum
of 4 m/s² already takes 112.5 m on a level road, even with an immediate
reaction. Increasing the threshold alone can still leave too little room
because the response to a distant leader can be weak.

**What METS-R adds.** The [HERMAN implementation](../METS_R/src/mets_r/behavior/carfollowing/HermanCarFollowing.java)
first calculates the usual free-flow, following or emergency response.
When a leader is present, it checks whether the follower could take that
step and then brake to a stop if the leader began braking immediately.
It keeps the driver's request if it fits, otherwise it reduces the next
speed to the highest feasible value. This check is a METS-R extension.
The original headway thresholds and response coefficients are unchanged.

The available distance is the current bumper gap minus `HERMAN_MIN_GAP`
plus the leader's stopping distance, `leaderSpeed² / (2 × leaderBrake)`.
For a conservative estimate, `leaderBrake` is the greatest of the two
vehicles' grade-adjusted maximum braking rates and any stronger braking
already observed from the leader. All braking rates here are positive
magnitudes. A stationary leader contributes zero distance.

The follower uses the same distance calculation as `Vehicle.move()`.
For step duration `dt`, current speed `v`, proposed next speed `w` and
maximum braking rate `b`, the distance through the final stop is

```text
dt × (v/2 + w + max(0, w − b × dt) + max(0, w − 2 × b × dt) + …)
```

Each step covers the average of its starting and ending speeds times
`dt`, including the step that ends at zero. The code solves this sum
directly. It does not simulate future ticks. If a cut-in or a newly visible
queue leaves too little space even for maximum braking, the vehicle brakes
as hard as it can. The existing movement limit can still intervene.

**Regression case.** With a stationary leader initially 400 m ahead, a
follower cruising at 30 m/s and 0.2 s steps, braking previously began at
40 m and the movement limit forced a stop at zero clearance. With the
sample settings, braking begins at 118 m and the car stops 2.5 m behind
the leader without exceeding 4 m/s². The constraint can change trajectories
and queue lengths in existing HERMAN runs.

### Traffic lights and stop signs

These rules limit the acceleration of every car-following model, also while the driver
follows another vehicle.

- **Looking ahead.** The driver looks along the route for as far as normal braking
  (2.04 m/s²) needs to stop the vehicle. This can include several short roads.
- **Red lights and stop signs.** The vehicle brakes normally toward a stop line that is
  more than one road away. On the last road before it, the vehicle slows down more gently
  and earlier. If there is too little room for that, for example because the light has
  just changed, it brakes as hard as its car-following model allows.
- **Yellow lights.** The driver stops if normal braking is enough, and a vehicle that
  stands at the line stays there. Otherwise the driver passes if the vehicle gets there before
  the light turns red, at its current speed or while it slows down for the speed limit of the
  next road. If neither is possible, it brakes harder. Once even full braking cannot stop
  the vehicle, it drives on.

Vehicles cannot cross the line at a red light. One that had decided to pass, but was held up by
the vehicle ahead, can therefore still stop abruptly.

Earlier versions looked only at the end of the current road and drove through yellow lights.
`HERMAN` also ignored red lights while it followed another vehicle. Vehicles therefore often
stopped within a single step at the line. Fewer vehicles now pass in each cycle, so trips
through many lights take longer. On a test day in New York, the mean trip time rose by 2.7%.

### Crossing into the next segment

A road, a connector and the next road are separate segments. A step that reaches the end
of one continues on the next with the distance that is left, so vehicles keep their speed
across segments. Each crossing passes the usual checks: signal, right of way, space in
the receiving lane, and the vehicles that crossed earlier in the same step. If the vehicle
may not cross, the rest of the step is lost. On a co-simulated road, the vehicle appears
at the entrance, and the other simulator moves it from there.

The step is divided over the segments by distance. Travel times of roads can therefore
include fractions of a step.

On a closed ring at 20 m/s, a 250 m road and its 0.24 m connector take 62.56 steps of
0.2 s, as they should. Earlier versions lost the rest of the step at each segment and
needed 64 steps, 2.3% more.

`HERMAN` results change the most. It keeps any headway between `H_LOWER` and `H_UPPER`,
and the lost distance used to push platoons to the short end of that range. On the same
ring with one lane and 60 vehicles per km, flow fell from about 2,160 to 1,840 vehicles per
hour. Recalibrate `HERMAN` capacities that were measured with earlier versions.

## Changes to the sample settings

| Setting | Earlier | Current | Meaning |
| --- | ---: | ---: | --- |
| `CAR_FOLLOWING_MODEL` | `HERMAN` | `IDM` | Default car-following model. |
| `HERMAN_MIN_GAP` | Unset | 2.5 | Bumper clearance in metres reserved when stopping. Older files default to 2.5 m. Zero removes the clearance allowance and keeps the stopping check active. |
| `MIN_LEAD`, `MIN_LAG` | 3, 5 | 0.9144, 1.524 | Smallest gaps for a required `AHMED` change, converted from feet. |
| `minLeadDLC`, `minLagDLC` | 0.05, 0.05 | 0.9144, 1.524 | The same for an optional change. |
| `MLCgamma` | 2.5e-5 | 2.691e-4 | The published constant per m² instead of per ft². |
| `WIEDEMANN74_TAU` | 1 | 0 | The collision limit reacts within one step. |
| `WIEDEMANN_JERK_LIMIT` | 3 | 0 | No jerk limit, as in the published models. |
| `LC2013_KEEP_RIGHT_PARAM` | 0 | 1 | Enable keep-right motivation. |
| `LC2013_KEEP_RIGHT_ACCEPTANCE_TIME` | 5 | −1 | Adapt the horizon to speed. A nonnegative value specifies seconds before speed-factor scaling. |
| `LC2013_SPEED_GAIN_THRESHOLD` | 0.1 | 0.2 | Base threshold for accumulated gain. |
| `LC2013_SPEED_GAIN_LOOKAHEAD` | 5 | 0 | Use the normal following headway as the minimum when comparing lane speeds. |
| `KRAUSS_ACTION_STEP_LENGTH` | 1 | 0 | Make a new decision every simulation step. |
| `DESIRED_SPEED_STD` | Fixed at 0.5 | 0.5 | Random variation in the desired speed, in m/s. Zero turns it off. |

Copy the `AHMED` and Wiedemann values into older configuration files to get
the corrected gaps. Results from earlier versions will change.

## Reference checks

[VehiclePositionTest](../METS_R/src/test/java/mets_r/mobility/VehiclePositionTest.java)
contains the numerical fixtures and network tests. Run the Maven `verify`
goal from the project root. These tests run offline without SUMO.

The reference used SUMO 1.18.0, 0.2 s steps and a level approach. For
lane changing, a 5 m car started at 15 m and maintained 10 m/s. With the
left lane ending at 996 m, both models requested a rightward change
with 113 m remaining. On two continuing lanes with a 5 s acceptance
time, the first keep-right request in METS-R came one step earlier
(935 m remaining versus 933 m). Cars starting on the right stayed there.
The comparison concerns the first decision, before the METS-R maneuver
has taken time to finish.

For car following, the SUMO reference used ballistic integration,
a 20 m/s speed limit, speed factor 1, maximum acceleration 3 m/s²,
deceleration 4.5 m/s², emergency deceleration 9 m/s², minimum gap 2.5 m,
headway 1 s and sigma 0. The tests cover 11 initial states per model
for Krauss and IDM. In a 30 s follow-up the follower started at 15 m
at 12 m/s. A 5 m leader started at 52 m and held 10 m/s. The trajectory
checks compare final position and speed. These deterministic checks
do not establish agreement for randomized drivers, lane changes or
junctions.

For `AHMED`, the smallest accepted gap was measured for 40 combinations of
speeds, side and distance to the junction. All matched the equations above to
within 1 cm. The tests cover 14 such gaps and the braking limits. They also
check that vehicles beyond either end of the road get the same gaps as those on
it, for `AHMED` and `LC2013`.

The Wiedemann models were compared with SUMO 1.18.0 for one driver with the
same factors in both simulators. Steady gaps behind a leader at 5 to 30 m/s
agreed within 0.3 m for `WIEDEMANN74` and 0.7 m for `WIEDEMANN99`. Approaching
a stopped vehicle at 8 to 30 m/s, `WIEDEMANN99` started to brake at the same
distance as SUMO, from 64 m to 154 m. It stops at CC0, whereas SUMO creeps
closer.
