// Oracle for fukuii's ML-DSA-65 precompile tests. It reproduces the Run logic of
// core-geth PR #708 / go-ethereum PR #36324 (both built on cloudflare/circl) over the
// precompile's concatenated input, so its answers are what those clients return.
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"

	"github.com/cloudflare/circl/sign/mldsa/mldsa65"
)

type tc struct {
	Source  string   `json:"source"`
	ID      string   `json:"id"`
	Comment string   `json:"comment"`
	Pk      string   `json:"pk"`
	Sig     string   `json:"sig"`
	Msg     string   `json:"msg"`
	Ctx     string   `json:"ctx"`
	Label   bool     `json:"label"`
	Flags   []string `json:"flags"`
}

func h(s string) []byte {
	b, err := hex.DecodeString(s)
	if err != nil {
		panic(err)
	}
	return b
}

// run is the reference precompile body (core-geth #708 precompile_mldsa65.go Run).
func run(input []byte) bool {
	pkLen, sigLen := mldsa65.PublicKeySize, mldsa65.SignatureSize
	if len(input) < pkLen+sigLen {
		return false
	}
	var pk mldsa65.PublicKey
	if err := pk.UnmarshalBinary(input[:pkLen]); err != nil {
		return false
	}
	return mldsa65.Verify(&pk, input[pkLen+sigLen:], nil, input[pkLen:pkLen+sigLen])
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

func main() {
	var cases []tc
	b, _ := os.ReadFile(os.Args[1])
	if err := json.Unmarshal(b, &cases); err != nil {
		panic(err)
	}
	var outs []outcome
	mismatch := 0
	for _, c := range cases {
		pk, sig, msg, ctx := h(c.Pk), h(c.Sig), h(c.Msg), h(c.Ctx)
		input := append(append(append([]byte{}, pk...), sig...), msg...)
		got := run(input)
		// Sanity: for well-formed lengths, circl with the vector's own context must agree with its label.
		if len(pk) == mldsa65.PublicKeySize && len(sig) == mldsa65.SignatureSize && len(ctx) <= 255 {
			var p mldsa65.PublicKey
			if p.UnmarshalBinary(pk) == nil {
				if mldsa65.Verify(&p, msg, ctx, sig) != c.Label {
					mismatch++
					fmt.Fprintln(os.Stderr, "label mismatch", c.Source, c.ID)
				}
			}
		}
		s := sha256.Sum256(input)
		outs = append(outs, outcome{c.Source, c.ID, len(input), hex.EncodeToString(s[:]), got})
	}
	fmt.Fprintln(os.Stderr, "cases", len(cases), "label mismatches", mismatch)
	enc, _ := json.MarshalIndent(outs, "", "  ")
	os.WriteFile("oracle-outcomes.json", append(enc, '\n'), 0o644)

	// EVM-specific edge cases EIP-8355 asks for: empty message, word boundaries, one byte short/over.
	var seed [32]byte
	copy(seed[:], []byte("fukuii elysium ml-dsa-65 edges!!"))
	pk, sk := mldsa65.NewKeyFromSeed(&seed)
	pkb, _ := pk.MarshalBinary()
	var edges []edge
	add := func(name string, in []byte) { edges = append(edges, edge{name, hex.EncodeToString(in), run(in)}) }
	sign := func(msg []byte) []byte {
		sig := make([]byte, mldsa65.SignatureSize)
		if err := mldsa65.SignTo(sk, msg, nil, false, sig); err != nil {
			panic(err)
		}
		return sig
	}
	cat := func(parts ...[]byte) []byte {
		var o []byte
		for _, p := range parts {
			o = append(o, p...)
		}
		return o
	}
	for _, n := range []int{0, 1, 31, 32, 33, 63, 64, 65, 1024} {
		msg := make([]byte, n)
		for i := range msg {
			msg[i] = byte(i*7 + n)
		}
		sig := sign(msg)
		add(fmt.Sprintf("valid, %d-byte message", n), cat(pkb, sig, msg))
	}
	empty := sign(nil)
	full := cat(pkb, empty)
	add("valid empty message, one byte short of the minimum", full[:len(full)-1])
	add("valid empty message, one trailing zero byte (message becomes 0x00)", cat(full, []byte{0}))
	m32 := make([]byte, 32)
	s32 := sign(m32)
	add("valid 32-byte message, truncated by one byte", cat(pkb, s32, m32[:31]))
	add("valid 32-byte message, extended by one byte", cat(pkb, s32, m32, []byte{0}))
	flip := func(in []byte, i int) []byte { o := append([]byte{}, in...); o[i] ^= 1; return o }
	base := cat(pkb, s32, m32)
	add("bit flip in public key rho", flip(base, 0))
	add("bit flip in public key t1", flip(base, 1000))
	add("bit flip in signature c_tilde", flip(base, 1952))
	add("bit flip in signature last byte (hint region)", flip(base, 1952+3309-1))
	add("bit flip in message", flip(base, 1952+3309))
	add("all-zero input of minimum length", make([]byte, 1952+3309))
	ff := make([]byte, 1952+3309+32)
	for i := range ff {
		ff[i] = 0xff
	}
	add("all-0xff input", ff)
	add("empty input", nil)
	add("signature with context \"ctx\" (precompile uses empty context)", func() []byte {
		sig := make([]byte, mldsa65.SignatureSize)
		if err := mldsa65.SignTo(sk, m32, []byte("ctx"), false, sig); err != nil {
			panic(err)
		}
		return cat(pkb, sig, m32)
	}())
	add("public key and signature swapped order", cat(s32[:1952], pkb, s32[1952:], m32)[:0+len(base)])
	enc, _ = json.MarshalIndent(edges, "", "  ")
	os.WriteFile("edge-cases.json", append(enc, '\n'), 0o644)
	fmt.Fprintln(os.Stderr, "edges", len(edges))
}
