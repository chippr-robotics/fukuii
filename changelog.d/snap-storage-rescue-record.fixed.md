- **SNAP storage download: a contract that lost a range is always handed to healing.** When the download moves such a
  contract on, it now records it for healing first, and the storage phase does not end while a downloaded chunk still
  waits for its turn. After a pivot move the node no longer asks again for ranges of contracts it already gave up on.
