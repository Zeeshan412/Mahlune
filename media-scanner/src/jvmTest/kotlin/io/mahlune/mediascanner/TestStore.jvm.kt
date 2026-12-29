package io.mahlune.mediascanner

import app.cash.sqldelight.db.SqlDriver
import io.mahlune.mediastore.mediaStoreJdbcDriver

internal actual fun newTestDriver(): SqlDriver = mediaStoreJdbcDriver(":memory:")
