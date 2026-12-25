- **An RPC call runs with at most 2^63−1 gas (B-1164, spec 039).** With `network.rpc.gas-cap = 0`, a `gas` argument (or,
  for `eth_estimateGas`, an overridden block gas limit) above 2^63−1 is now lowered to 2^63−1, where go-ethereum passes
  it through: the GAS opcode, traces, the gas × price balance check and error texts see the lower figure. Every other
  input, and any node with a gas cap set (the default is 50,000,000), is unaffected.
