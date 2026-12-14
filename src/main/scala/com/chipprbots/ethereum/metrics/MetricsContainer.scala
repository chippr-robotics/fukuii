package com.chipprbots.ethereum.metrics

/** An object that contains metrics, typically owned by an application component. We also use it as a marker trait, so
  * that subclasses can easily give us an idea of what metrics we implement across the application.
  *
  * **First touch before `configure` (B-427)**: an object touched before the node configures its metrics holds meters of
  * the default registry, a composite that `Metrics.configure` adds the exported registry to; Micrometer registers the
  * meters it already holds on a registry added to it, so they are exported. Counts made before that are not.
  */
trait MetricsContainer:
  final lazy val metrics: Metrics = Metrics.get()
