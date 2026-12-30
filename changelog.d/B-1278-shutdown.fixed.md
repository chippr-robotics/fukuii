- **A stop of the node no longer logs an error of peer discovery (B-1278).** Discovery had already been released, and its
  manager gave the closed thread pool one more, empty task: `Task ... rejected from ... ThreadPoolExecutor[Terminated]`.
