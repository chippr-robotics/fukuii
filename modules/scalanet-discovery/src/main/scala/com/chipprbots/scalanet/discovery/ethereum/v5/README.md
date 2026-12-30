# Node Discovery v5

The discv5 side of node discovery, version 5.1 of the
[wire protocol](https://github.com/ethereum/network-specs/blob/master/discovery/discv5/discv5-wire.md) and its
[theory](https://github.com/ethereum/network-specs/blob/master/discovery/discv5/discv5-theory.md). It shares one UDP
port with discv4. The plan is in `specs/041-discv5-discovery/`. Topic discovery is not implemented.

| Part | Files |
|---|---|
| Wire format and cryptography | `Packet`, `Payload`, `Session`, `MessageCipher`; the RLP codecs are in the root's `V5RLPCodecs` |
| State shared by both sides, bounded and thread-safe | `SessionStore`, `ActiveCalls` |
| Incoming packets, on the network thread | `Discv5SyncResponder`, with `Discv5Limits` and `Discv5Counters` |
| Requests of our own | `DiscoveryNetwork`, `Contact`, `CheckedNode` |
| Records we give to others | `BystanderEnrTable` |

Only the responder reads packets, creates sessions and answers challenges. `DiscoveryNetwork` registers a request in
`ActiveCalls`, sends it and waits; the responder finds it there when a challenge or an answer arrives. Both need the same
`SessionStore` and `ActiveCalls`.

`DiscoveryService` and `DiscoveryConfig` are not in use yet and will be rewritten.

The specs with real keys are in the root module, in `network/discovery`: `Discv5SyncResponderSpec` and
`Discv5NetworkSpec`.
