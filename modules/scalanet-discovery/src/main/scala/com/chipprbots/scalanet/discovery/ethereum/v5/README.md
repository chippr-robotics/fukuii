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
| Records we give to others | `NodeTable`, the live nodes |
| Finding nodes | `DiscoveryService`, `NodeTable`, `Lookup` |

Only the responder reads packets, creates sessions and answers challenges. `DiscoveryNetwork` registers a request in
`ActiveCalls`, sends it and waits; the responder finds it there when a challenge or an answer arrives. Both need the same
`SessionStore` and `ActiveCalls`.

`DiscoveryService` runs on top: it enrols, keeps the `NodeTable` checked, takes in nodes that contact us or were found
over discv4 or DNS, and runs a `Lookup` when asked. The caller decides which of the found nodes may be dialled.

A lookup says of each node whether it has answered us at the address given. Only such a node may be dialled, is one of
those that lookups start from, or has a reserved place in the table.

These limits hold for each address and network; addresses of the local network are exempt:

| What | Limit |
|---|---|
| Places in the table (`NodeTable`) | 2 per /24 in a bucket, 10 in all, replacements included |
| Reserved places for nodes of our own chain | 8 in a bucket; 1 per /24 in a bucket, 3 in all. A node that has answered for long gives way only to one that has done so for half an hour. If all are taken, one goes round among those, every 10 minutes at most |
| Nodes of our own chain that lookups start from (`DiscoveryService.Origin`) | 16 peers we connected to, 24 from outside discv5, 24 that others named; 1 per network. Bootstrap nodes always have a place. Two of the four that a lookup starts from are peers we connected to, if there are any; the others are of any kind, or from the table |
| Nodes of our own chain that found no place among those | 64, 1 per network, for 2 hours. No lookup starts from them, but after half an hour they count as nodes that have answered for long |
| Bootstrap nodes, of any chain | If the last one answered, one more is among those four after 15 seconds, each in turn. Lookups are at most 64 s apart while the node wants peers. If none answers, there is a pause of 1 to 8 minutes after each round |
| Queries in one lookup | 64; 2 to one address, 8 to one network |
| The 16 closest nodes a lookup keeps | 2 per network |

`DiscoverySimulation`, in the test sources, measures how long a search takes and what share the nodes of a few
networks get. Run it after a change of these rules.

The specs with real keys are in the root module, in `network/discovery`: `Discv5SyncResponderSpec` and
`Discv5NetworkSpec`.
