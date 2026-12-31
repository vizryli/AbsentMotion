# Object Physics

Object Physics (`absent.objectphysics`) is a native effect. It has no shader; the work happens in Kotlin with the
same dyn4j 5.0.2 engine that Text Physics uses, and the native renderer only receives the resulting pose.

## How a frame is made

1. `PhysicsTextCache.apply` runs before every preview, scrub and export frame whenever the scene holds a visible
   Text Physics or Object Physics effect (`hasTextPhysics`).
2. `ObjectPhysicsCache.apply` asks `ObjectPhysicsStore` for the world that matches the scene. The key is the XML of
   every Object Physics layer, every visible 2D Collider layer and their parents, plus the scene size and frame rate,
   so any edit builds a fresh world and the preview updates on the next frame.
3. `ObjectPhysicsSimulation` steps one shared `World` at a fixed 1/120 s from the earliest Object Physics layer start.
   Every step is stored, and a frame is the linear blend of the two steps around its time, so playing, scrubbing in
   any order and exporting give the same numbers. Runs longer than ten minutes hold the last step.
4. The world pose of the layer origin is turned back into the layer's own location and rotation (through its parent
   with `decompose`) and sent with `NativeEngine.setLayerPose`. `OwnAt` in `styles.cpp` uses that pose instead of the
   keyframed location and rotation. Scale, opacity and every other property still follow the keyframes.

## Bodies

- Before Start Time, and the whole time when Static or Baked is on, the body has infinite mass and follows the
  keyframes with a matching velocity, so it can push dynamic bodies.
- At Start Time it turns dynamic at its keyframed pose with Start Speed (pixels per second) and Start Spin (degrees per
  second). Gravity is per body (world gravity is zero and each body adds its own), so every layer can have its own
  strength and direction. Air Drag and Spin Drag are dyn4j linear and angular damping. Lock Rotation uses
  `MassType.FIXED_ANGULAR_VELOCITY`.
- All dynamic bodies are bullets and the world uses continuous collision detection for everything.
- A filter decides pairs: objects hit every 2D Collider, the screen edges only when Screen Edges is on, the floor
  that matches their own Floor Height, and each other only when both have Collide With Objects on.
- Friction mixes with `min` and bounciness with `max`; walls and colliders use zero bounciness and a very high
  friction so the object's own values decide.

## Hitbox

All hitbox math is in layer space before scale (`objectHitbox`). A frame centred on the outline's bounding box is
moved by Offset, scaled by Width and Height and turned by Rotation. Auto uses the layer outline from
`collisionContours` (glyph outlines for text, the solid part of a picture once it has been fitted). Box, Circle and
Triangle are unit shapes in that frame. Custom Polygon keeps its points in the hidden `points` property as unit
coordinates. Concave outlines are split into convex parts with `physicsMesh`.

The preview draws the convex parts and the outline while the layer is selected and playback is stopped
(`HitboxOverlay`). It is a Compose overlay, so it never reaches an export.

## Bake to Keyframes

`bakeObjectPhysics` samples the world on every shown frame after Start Time, writes linear location and rotation
keyframes (keeping keyframes before Start Time) and turns on Baked, in one edit, so a single undo removes it.

## Text Physics

Every Object Physics layer on the main timeline is added to each Text Physics simulation as a moving collider that follows the
simulated pose, so letters land on and are pushed by objects. The coupling is one way: letters do not push objects, because the
object world is computed first and must not depend on the letters.

## Fast impacts

dyn4j's continuous collision moves a fast body back to the time of impact but keeps its velocity, which can let it slip through a
thin collider on the next step. A time of impact is only accepted when the body would otherwise sink at least 0.5 px into the
other body during that step; the approaching velocity is then removed. Slower contacts are left to the normal solver, so objects
tip over, roll down slopes and spin from off-centre hits instead of skating on a corner.
