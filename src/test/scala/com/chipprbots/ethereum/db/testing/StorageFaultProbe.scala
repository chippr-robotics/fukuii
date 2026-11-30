package com.chipprbots.ethereum.db.testing

/** Raises an exception from a frame of the `db` package, as a storage read that fails does. */
object StorageFaultProbe:
  def raise(): Throwable = throw new IllegalArgumentException("raised in the db package")
