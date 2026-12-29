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
| Finding nodes | `DiscoveryService`, `NodeTable`, `Lookup` |

Only the responder reads packets, creates sessions and answers challenges. `DiscoveryNetwork` registers a request in
`ActiveCalls`, sends it and waits; the responder finds it there when a challenge or an answer arrives. Both need the same
`SessionStore` and `ActiveCalls`.

`DiscoveryService` runs on top: it enrols, keeps the `NodeTable` checked, takes in nodes that contact us or were found
over discv4 or DNS, and runs a `Lookup` when asked. The caller decides which of the found nodes may be dialled.

The specs with real keys are in the root module, in `network/discovery`: `Discv5SyncResponderSpec` and
`Discv5NetworkSpec`.
