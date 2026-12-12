import NCad.Model
import Std.Data.HashMap
import Std.Data.HashSet

namespace NCad

opaque EdnValue : Type

/-- A change at a document path, optionally inside the node's metadata.
    An absent side means insertion or removal. EDN nil is a present value. -/
structure Edit where
  path : Array EdnValue
  metaPath : Option (Array EdnValue) := none
  before : Option EdnValue := none
  after : Option EdnValue := none

/-- A native OpenCascade body in the build worker process. -/
opaque OccBody : Type

abbrev BodyId := String
abbrev InstanceId := String

/-- Local X, Y, Z axes followed by the world origin in mm. -/
abbrev Placement := Vector Float 12

/-- A visible occurrence of a local body. No placement means identity. -/
structure Instance where
  bodyId : BodyId
  placement : Option Placement := none
  /-- Break ties by instance ID. Mesh and drawing indices use the same order. -/
  order : Nat := 0
  sourceId : Option String := none

/-- One published revision. Unplaced bodies are retained but invisible. -/
structure Scene where
  snapshot : Snapshot
  bodies : Std.HashMap BodyId OccBody
  instances : Std.HashMap InstanceId Instance

inductive GeometryChange where
  /-- Build the full scene from scratch, including when the builder code changes. -/
  | initial (after : Document)
  /-- Update from the document of the last successfully published scene to the target document. -/
  | update (before after : Document) (edits : Array Edit)

/-- Insert or replace by ID. The put and remove ID sets must be disjoint. -/
structure Patch (Key Value : Type) [BEq Key] [Hashable Key] where
  put : Std.HashMap Key Value := {}
  remove : Std.HashSet Key := {}

/-- Publish both patches atomically. Every remaining instance must reference
    a body in the resulting scene. Omitted changes preserve existing values. -/
structure ScenePatch where
  bodies : Patch BodyId OccBody := {}
  instances : Patch InstanceId Instance := {}

/-- Contract for the user repository's `update-scene` function.
    The scene takes ownership of bodies.put on publication. Failed builds
    release all temporary bodies and keep the last published scene. -/
abbrev UpdateScene := GeometryChange → IO ScenePatch

end NCad
