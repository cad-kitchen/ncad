import Std.Data.HashMap

set_option autoImplicit false

namespace NCad

/-- The user defines the keys of this EDN project map and their meaning. -/
opaque Document : Type

abbrev ProjectId := String
abbrev CommandSource := String
abbrev Command := Document → Document

structure Snapshot where
  revision : Nat
  document : Document

structure ModelChange where
  before : Snapshot
  after : Snapshot

structure WalEntry where
  projectId : ProjectId
  revision : Nat
  source : CommandSource
  transactionId : Option String := none
  signature : Option String := none
  /-- A journaled no-op retains the current revision. -/
  unchanged : Bool := false

structure Receipt where
  revision : Nat
  signature : String

/-- cad-model's interface to the PostgreSQL journal for one workspace. -/
structure Wal where
  /-- Durably record the initial document at revision zero. An existing project ID
      raises an error and preserves the original journal. -/
  createProject : ProjectId → Document → IO Unit
  /-- Append a command to an existing project. Return successfully only after
      PostgreSQL has durably committed the entry. -/
  append : WalEntry → IO Unit
  /-- Look up a committed transaction ID within its project. -/
  transaction : ProjectId → String → IO (Option Receipt)
  /-- Start each project from its recorded initial document and replay its committed
      commands in order. Include projects that have only revision zero. -/
  recover : IO (Std.HashMap ProjectId Snapshot)
  /-- Revision zero returns the recorded initial snapshot.
      Return none if the project or revision does not exist. -/
  snapshotAt : ProjectId → Nat → IO (Option Snapshot)

abbrev Unsubscribe := IO Unit

structure TransactionOptions where
  baseRevision : Option Nat := none
  transactionId : Option String := none

inductive TransactionResult where
  | applied (snapshot : Snapshot)
  | duplicate (revision : Nat)

/-- Interface of a running cad-model instance. -/
structure CadModel where
  createProject : ProjectId → Document → IO Snapshot
  snapshot : ProjectId → IO (Option Snapshot)
  /-- If the command leaves the document (including nested metadata) unchanged, return the
      current snapshot without notifying subscribers. For a changed document, wait for
      `Wal.append` to succeed before exposing the new revision through `snapshot` and
      notifying subscribers. If the append fails, propagate the error, keep the previous
      snapshot, and send no notification. -/
  transact : ProjectId → CommandSource → IO Snapshot
  /-- The options arity of transact!. Under the same project lock, check for
      a retry before checking baseRevision. A matching retry returns its original
      revision without executing the command. A conflicting request fails. -/
  transactWith : ProjectId → CommandSource → TransactionOptions → IO TransactionResult
  /-- Notify the subscriber with the snapshots before and after each change.
      Return an action that cancels the subscription. -/
  subscribe : ProjectId → (ModelChange → IO Unit) → IO Unsubscribe

abbrev Projects := IO.Ref (Std.HashMap ProjectId Snapshot)

def withLockedSnapshot {α : Type} : Projects → ProjectId → (Snapshot → IO α) → IO α :=
  sorry

def tryUpdate : Snapshot → CommandSource → Except String (Option Snapshot) :=
  sorry

def reset : Projects -> ProjectId → Snapshot → IO Snapshot :=
  sorry

opaque commandSignature : CommandSource → Option Nat → String

def transactWithImpl (wal : Wal) (projects : Projects) (id : ProjectId) (source : CommandSource)
    (options : TransactionOptions) : IO TransactionResult :=
  withLockedSnapshot projects id fun before => do
    let signature := options.transactionId.map fun _ => commandSignature source options.baseRevision
    if let some tx := options.transactionId then
      if let some receipt ← wal.transaction id tx then
        if some receipt.signature != signature then
          throw (IO.userError "Transaction ID conflict")
        return .duplicate receipt.revision
    if let some base := options.baseRevision then
      if base != before.revision then throw (IO.userError "Revision conflict")
    let entry : WalEntry := { projectId := id, revision := before.revision, source,
                              transactionId := options.transactionId, signature }
    match tryUpdate before source with
    | .error msg => throw (IO.userError msg)
    | .ok none =>
      if options.transactionId.isSome then wal.append { entry with unchanged := true }
      return .applied before
    | .ok (some after) =>
      wal.append { entry with revision := after.revision }
      return .applied (← reset projects id after)

def transactImpl (wal : Wal) (projects : Projects) (id : ProjectId) (source : CommandSource) : IO Snapshot := do
  let .applied snapshot ← transactWithImpl wal projects id source {}
    | throw (IO.userError "Unexpected retry without a transaction ID")
  return snapshot

def CadModel.start (wal : Wal) : IO CadModel := do
  let recovered ← wal.recover
  let projects <- IO.mkRef recovered
  return {
    snapshot  := fun id => do
      let current <- projects.get
      return current.get? id
    transact  := transactImpl wal projects
    transactWith := transactWithImpl wal projects
    subscribe := sorry
    createProject := fun id initialDocument => do
      wal.createProject id initialDocument
      reset projects id { revision := 0, document := initialDocument }
  }

end NCad
