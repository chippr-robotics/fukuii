## 🚂 Meet marshal, fukuii's newest agent
marshal makes up the release train and keeps the signals honest: versions, tags, Docker images, CI workflows, the changelog, and the Hive gates that must pass before a change merges. It does not touch client code. A red gate caused by the node goes to the agent that owns that code, with the log.

It exists because of 0.13.1: a fix that missed the 0.13.0 images, a gate that passed with 0 tests, and a bot push that did not compile.

https://docs.fukuii.com/blog/2026/11/28/meet-marshal/
