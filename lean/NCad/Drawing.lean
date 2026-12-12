import NCad.Geometry

set_option autoImplicit false

namespace NCad

abbrev DrawingName := String

structure Point2 where
  x : Float
  y : Float

structure Vec3 where
  x : Float
  y : Float
  z : Float

/-- World coordinates in mm, with perpendicular unit axes. -/
structure ViewPlane where
  origin : Vec3
  normal : Vec3
  xAxis : Vec3

/-- Distances on either side of the plane, along its normal, in mm. -/
structure ProjectionDepth where
  front : Float
  back : Float

opaque GroupFilter : Type
opaque PaperStyle : Type

/-- The saved view resolved to a plane and effective settings for this request. -/
structure DrawingView where
  /-- Display name. Renaming a view does not change its method. -/
  name : String
  /-- Dispatch key for the repository's make-view multimethod. -/
  method : DrawingName
  plane : ViewPlane
  widthMm : Float
  heightMm : Float
  depth : ProjectionDepth
  scale : Float
  style : String
  paperStyle : PaperStyle
  filters : Array GroupFilter := #[]
  /-- Projection only. Set to false to include hidden edges. -/
  visibleOnly : Bool := true

/-- Stable IDs and the instance's index in the unfiltered mesh manifest. -/
structure DrawingSource where
  bodyId : BodyId
  instanceId : InstanceId
  instanceIndex : Nat

structure DrawingTarget where
  source : DrawingSource
  shape : OccBody

inductive Curve2 where
  | line (a b : Point2)
  | arc (a via b : Point2)
  | circle (center : Point2) (radius : Float)
  | bezier (poles : Array Point2) (weights : Option (Array Float))

structure DrawingEdge where
  source : DrawingSource
  curve : Curve2

/-- Intersect targets with the view plane, independently of projection depth. -/
opaque Kernel.section : Array DrawingTarget → DrawingView → IO (Array DrawingEdge)
/-- Project targets onto the same plane using the view's depth and visibility settings. -/
opaque Kernel.project : Array DrawingTarget → DrawingView → IO (Array DrawingEdge)

/-- Drawing properties carry data, including the source-bearing edges returned by OCC.
    Keyword names are written without the leading colon. Map keys are unique. -/
inductive DrawingNodeProps.Value where
  | nil
  | text (value : String)
  | keyword (name : String)
  | number (value : Float)
  | bool (value : Bool)
  | vector (items : Array DrawingNodeProps.Value)
  | map (entries : List (String × DrawingNodeProps.Value))
  | edges (items : Array DrawingEdge)

abbrev DrawingNodeProps := List (String × DrawingNodeProps.Value)

/-- One Hiccup node, [tag props & children]. Children keep their drawing order. -/
structure DrawingNode where
  tag : String
  props : DrawingNodeProps := []
  children : Array DrawingNode := #[]

/-- The snapshot and filtered bodies belong to the same project revision.
    The attached build supplies both the geometry and the drawing methods. -/
structure DrawingContext where
  projectId : ProjectId
  snapshot : Snapshot
  view : DrawingView
  /-- Placed bodies matching the view filters, borrowed for this invocation. -/
  targets : Array DrawingTarget

/-- Dispatch on the view's method. Consumers interpret tags and lay out annotations. -/
abbrev MakeView := DrawingName → DrawingContext → IO DrawingNode

end NCad
