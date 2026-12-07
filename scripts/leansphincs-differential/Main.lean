import EthLib.Cryptography.Sphincs.KeyGen
import EthLib.Cryptography.Sphincs.Sign
import EthLib.Cryptography.Sphincs.Serialization
import EthLib.Base.Bytes

/-! Driver over EthLib's leanSPHINCS, mirroring `EthLib.Cryptography.Sphincs.Exports` (keyGenExport,
signExport, verifyExport) without the Python C-ABI layer. One request per stdin line, hex without 0x:

  keygen <seed>               -> <pk>
  sign <seed> <msg>           -> <sig>
  verify <pk> <msg> <sig>     -> 1 | 0 | err
-/

open EthLib.Cryptography.Sphincs
open EthLib.Cryptography.Sphincs.Constants

def hexDigit (c : Char) : Option UInt8 :=
  if '0' ≤ c ∧ c ≤ '9' then some (c.toNat - '0'.toNat).toUInt8
  else if 'a' ≤ c ∧ c ≤ 'f' then some (c.toNat - 'a'.toNat + 10).toUInt8
  else none

def unhex (s : String) : Option ByteArray := Id.run do
  let cs := s.toList.toArray
  if cs.size % 2 != 0 then return none
  let mut out := ByteArray.empty
  for i in [0:cs.size / 2] do
    match hexDigit cs[2*i]!, hexDigit cs[2*i+1]! with
    | some h, some l => out := out.push (h * 16 + l)
    | _, _ => return none
  return some out

def hex (b : ByteArray) : String :=
  let d := "0123456789abcdef".toList.toArray
  b.foldl (fun acc x => acc.push d[(x / 16).toNat]! |>.push d[(x % 16).toNat]!) ""

def keyGenB (seed : ByteArray) : Except String ByteArray := do
  let some s := EthLib.Base.exactBytes? SEED_LEN seed | throw "bad seed"
  let (_, pk) := keyGen s
  return encodePublicKey pk

def signB (seed msg : ByteArray) : Except String ByteArray := do
  let some s := EthLib.Base.exactBytes? SEED_LEN seed | throw "bad seed"
  let some m := EthLib.Base.exactBytes? MESSAGE_LEN msg | throw "bad msg"
  match sign ⟨s⟩ m with
  | .ok sig => return encodeSignature sig
  | .error _ => throw "sign error"

def verifyB (pk msg sig : ByteArray) : String :=
  match decodePublicKey pk, EthLib.Base.exactBytes? MESSAGE_LEN msg, decodeSignature sig with
  | .ok p, some m, .ok s => if verify p m s then "1" else "0"
  | _, _, _ => "err"

def clean (s : String) : String := String.ofList (s.toList.filter (fun c => c != '\n' && c != '\r'))

def handle (line : String) : String :=
  match (clean line).splitOn " " with
  | ["keygen", a] => match unhex a with
    | some s => match keyGenB s with | .ok r => hex r | .error e => s!"error {e}"
    | none => "error hex"
  | ["sign", a, b] => match unhex a, unhex b with
    | some s, some m => match signB s m with | .ok r => hex r | .error e => s!"error {e}"
    | _, _ => "error hex"
  | ["verify", a, b, c] => match unhex a, unhex b, unhex c with
    | some p, some m, some s => verifyB p m s
    | _, _, _ => "error hex"
  | _ => "error request"

partial def loop (i : IO.FS.Stream) (o : IO.FS.Stream) : IO Unit := do
  let line ← i.getLine
  if line.isEmpty then return
  if (clean line).isEmpty then loop i o else
  o.putStrLn (handle line)
  o.flush
  loop i o

def main : IO Unit := do
  loop (← IO.getStdin) (← IO.getStdout)
