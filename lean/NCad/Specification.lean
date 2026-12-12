import NCad.Model

namespace NCad

inductive Cell where
  | empty
  | text (value : String)
  | number (value : Float)

structure CellRange where
  row : Nat
  col : Nat
  rowSpan : Nat
  colSpan : Nat

inductive HAlign where
  | left | center | right

inductive VAlign where
  | top | middle | bottom

structure CellStyle where
  fontFamily : Option String := none
  fontSizeMm : Option Float := none
  bold       : Option Bool := none
  horizontal : Option HAlign := none
  vertical   : Option VAlign := none
  paddingMm  : Option Float := none
  wrapText   : Option Bool := none

structure RangeFormat where
  range : CellRange
  style : CellStyle

/-- Map each selected body ID to its instance indices. none selects the whole body. -/
abbrev RowTargets := Std.HashMap String (Option (Array Nat))

structure SpecTable where
  cells : Array (Array Cell)
  merges       : Array CellRange := #[]
  defaultStyle : CellStyle := {}
  formats      : Array RangeFormat := #[]
  rowTargets : Option (Array (Option RowTargets)) := none

abbrev SpecificationName := String

/-- Dispatch on a registered name in the attached repository and evaluate at the requested revision. -/
abbrev MakeSpecification := SpecificationName → Snapshot → SpecTable

end NCad
