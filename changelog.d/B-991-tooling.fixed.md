- **Probe and dependency-review tooling fixes (B-991).**
  - The Engine API fuzzer counts a head that did not advance as a `hang`, so its report fails as its exit status does.
  - The discovery probe's zeroed-signature case recomputes the hash after zeroing.
  - The accepted-advisory check rejects an inline `allow-ghsas` list, which has no line for each entry's reason and
    expiry.
  - Spec 037's quickstart (Q6 to Q8) runs the probes with the arguments they take.
