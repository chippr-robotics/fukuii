// Oracle for fukuii's ML-DSA precompile tests (EIP-8355: 0x12, 0x13, 0x14). For each parameter set it reproduces the
// Run logic of go-ethereum PR #36324 (and, for ML-DSA-65, core-geth PR #708), both built on cloudflare/circl, over the
// precompile's concatenated input, so its answers are what those clients return.
//
// Usage: go run . <dir holding cases-44.json, cases-65.json, cases-87.json from prep.py>
// Writes oracle-outcomes-<set>.json and edge-cases-<set>.json to the current directory.
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"

	"github.com/cloudflare/circl/sign/mldsa/mldsa44"
	"github.com/cloudflare/circl/sign/mldsa/mldsa65"
	"github.com/cloudflare/circl/sign/mldsa/mldsa87"
)

// suite is one parameter set: circl keeps each in its own package, with its own types.
type suite struct {
	name          string
	pkLen, sigLen int
	verify        func(pk, msg, ctx, sig []byte) bool
	// keygen returns the encoded public key and a deterministic signer.
	keygen func(seed [32]byte) (pk []byte, sign func(msg, ctx []byte) []byte)
}

func must(err error) {
	if err != nil {
		panic(err)
	}
}

var suites = []suite{
	{"44", mldsa44.PublicKeySize, mldsa44.SignatureSize,
		func(pkb, msg, ctx, sig []byte) bool {
			var pk mldsa44.PublicKey
			return pk.UnmarshalBinary(pkb) == nil && mldsa44.Verify(&pk, msg, ctx, sig)
		},
		func(seed [32]byte) ([]byte, func(msg, ctx []byte) []byte) {
			pk, sk := mldsa44.NewKeyFromSeed(&seed)
			return pk.Bytes(), func(msg, ctx []byte) []byte {
				sig := make([]byte, mldsa44.SignatureSize)
				must(mldsa44.SignTo(sk, msg, ctx, false, sig))
				return sig
			}
		}},
	{"65", mldsa65.PublicKeySize, mldsa65.SignatureSize,
		func(pkb, msg, ctx, sig []byte) bool {
			var pk mldsa65.PublicKey
			return pk.UnmarshalBinary(pkb) == nil && mldsa65.Verify(&pk, msg, ctx, sig)
		},
		func(seed [32]byte) ([]byte, func(msg, ctx []byte) []byte) {
			pk, sk := mldsa65.NewKeyFromSeed(&seed)
			return pk.Bytes(), func(msg, ctx []byte) []byte {
				sig := make([]byte, mldsa65.SignatureSize)
				must(mldsa65.SignTo(sk, msg, ctx, false, sig))
				return sig
			}
		}},
	{"87", mldsa87.PublicKeySize, mldsa87.SignatureSize,
		func(pkb, msg, ctx, sig []byte) bool {
			var pk mldsa87.PublicKey
			return pk.UnmarshalBinary(pkb) == nil && mldsa87.Verify(&pk, msg, ctx, sig)
		},
		func(seed [32]byte) ([]byte, func(msg, ctx []byte) []byte) {
			pk, sk := mldsa87.NewKeyFromSeed(&seed)
			return pk.Bytes(), func(msg, ctx []byte) []byte {
				sig := make([]byte, mldsa87.SignatureSize)
				must(mldsa87.SignTo(sk, msg, ctx, false, sig))
				return sig
			}
		}},
}

// run is the reference precompile body.
func (s suite) run(input []byte) bool {
	if len(input) < s.pkLen+s.sigLen {
		return false
	}
	return s.verify(input[:s.pkLen], input[s.pkLen+s.sigLen:], nil, input[s.pkLen:s.pkLen+s.sigLen])
}

type tc struct {
	Source  string `json:"source"`
	ID      string `json:"id"`
	Comment string `json:"comment"`
	Pk      string `json:"pk"`
	Sig     string `json:"sig"`
	Msg     string `json:"msg"`
	Ctx     string `json:"ctx"`
	Label   bool   `json:"label"`
}

type outcome struct {
	Source   string `json:"source"`
	ID       string `json:"id"`
	InputLen int    `json:"inputLength"`
	InputSHA string `json:"inputSha256"`
	Valid    bool   `json:"valid"`
}

type edge struct {
	Name  string `json:"name"`
	Input string `json:"input"`
	Valid bool   `json:"valid"`
}

func h(s string) []byte {
	b, err := hex.DecodeString(s)
	must(err)
	return b
}

func cat(parts ...[]byte) []byte {
	var o []byte
	for _, p := range parts {
		o = append(o, p...)
	}
	return o
}

func write(name string, v any) {
	enc, err := json.MarshalIndent(v, "", "  ")
	must(err)
	must(os.WriteFile(name, append(enc, '\n'), 0o644))
}

func (s suite) outcomes(dir string) {
	b, err := os.ReadFile(filepath.Join(dir, "cases-"+s.name+".json"))
	must(err)
	var cases []tc
	must(json.Unmarshal(b, &cases))
	outs := []outcome{}
	mismatch := 0
	for _, c := range cases {
		pk, sig, msg, ctx := h(c.Pk), h(c.Sig), h(c.Msg), h(c.Ctx)
		input := cat(pk, sig, msg)
		// Sanity: for well-formed lengths, circl with the vector's own context must agree with its label.
		if len(pk) == s.pkLen && len(sig) == s.sigLen && len(ctx) <= 255 && s.verify(pk, msg, ctx, sig) != c.Label {
			mismatch++
			fmt.Fprintln(os.Stderr, "label mismatch", s.name, c.Source, c.ID)
		}
		sum := sha256.Sum256(input)
		outs = append(outs, outcome{c.Source, c.ID, len(input), hex.EncodeToString(sum[:]), s.run(input)})
	}
	write("oracle-outcomes-"+s.name+".json", outs)
	fmt.Fprintln(os.Stderr, "ML-DSA-"+s.name, "cases", len(cases), "label mismatches", mismatch)
	if mismatch != 0 {
		os.Exit(1)
	}
}

// edges are the EVM-level cases EIP-8355 asks for: empty message, word boundaries, one byte short and over, framing.
func (s suite) edges() {
	header := s.pkLen + s.sigLen
	var seed [32]byte
	copy(seed[:], []byte("fukuii elysium ml-dsa-"+s.name+" edges!!"))
	pk, sign := s.keygen(seed)
	edges := []edge{}
	add := func(name string, in []byte) { edges = append(edges, edge{name, hex.EncodeToString(in), s.run(in)}) }
	for _, n := range []int{0, 1, 31, 32, 33, 63, 64, 65, 1024} {
		msg := make([]byte, n)
		for i := range msg {
			msg[i] = byte(i*7 + n)
		}
		add(fmt.Sprintf("valid, %d-byte message", n), cat(pk, sign(msg, nil), msg))
	}
	full := cat(pk, sign(nil, nil))
	add("valid empty message, one byte short of the minimum", full[:len(full)-1])
	add("valid empty message, one trailing zero byte (message becomes 0x00)", cat(full, []byte{0}))
	m32 := make([]byte, 32)
	s32 := sign(m32, nil)
	add("valid 32-byte message, truncated by one byte", cat(pk, s32, m32[:31]))
	add("valid 32-byte message, extended by one byte", cat(pk, s32, m32, []byte{0}))
	base := cat(pk, s32, m32)
	flip := func(i int) []byte { o := cat(base); o[i] ^= 1; return o }
	add("bit flip in public key rho", flip(0))
	add("bit flip in public key t1", flip(1000))
	add("bit flip in signature c_tilde", flip(s.pkLen))
	add("bit flip in signature last byte (hint region)", flip(header-1))
	add("bit flip in message", flip(header))
	add("all-zero input of minimum length", make([]byte, header))
	ff := make([]byte, header+32)
	for i := range ff {
		ff[i] = 0xff
	}
	add("all-0xff input", ff)
	add("empty input", nil)
	add("signature with context \"ctx\" (precompile uses empty context)", cat(pk, sign(m32, []byte("ctx")), m32))
	add("signature before public key", cat(s32, pk, m32))
	write("edge-cases-"+s.name+".json", edges)
	fmt.Fprintln(os.Stderr, "ML-DSA-"+s.name, "edges", len(edges))
}

func main() {
	for _, s := range suites {
		s.outcomes(os.Args[1])
		s.edges()
	}
}
