- **The discv5 responder follows the specification more closely (B-1278).** It accepts a handshake only with a valid
  record of the node that sent it, and stores the session and the record only after the whole handshake was checked. It
  passes on a node's record only if the record names the address the node uses and the node answered a PING there, and
  gives local addresses to local nodes only. A peer that restarts can shake hands again at once. Answers to FINDNODE
  stay within the recommended size, requests are limited for each source network, and what the responder remembers is
  bounded. discv5 packets no longer reach the discv4 decoder.
