package org.stohncoin.wallet.wallet

import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.stohncoin.wallet.runtime.CoreRpcException

class StorageFailureTest {
    @Test
    fun `disk full and sqlite full messages are storage failures`() {
        assertTrue(IllegalStateException("No space left on device").reportsStorageFailure())
        assertTrue(IllegalStateException("ENOSPC while writing chain").reportsStorageFailure())
        assertTrue(IllegalStateException("Disk full").reportsStorageFailure())
        assertTrue(IllegalStateException("Storage is full").reportsStorageFailure())
        assertTrue(IllegalStateException("database or disk is full").reportsStorageFailure())
        assertTrue(IllegalStateException("SQLITE_FULL").reportsStorageFailure())
        assertTrue(IllegalStateException("disk quota exceeded (EDQUOT)").reportsStorageFailure())
        assertTrue(IllegalStateException("Read-only file system").reportsStorageFailure())
    }

    @Test
    fun `wallet and database write messages are storage failures`() {
        assertTrue(CoreRpcException("database write failed").reportsStorageFailure())
        assertTrue(CoreRpcException("Error writing wallet database").reportsStorageFailure())
        assertTrue(CoreRpcException("failed to save wallet").reportsStorageFailure())
        assertTrue(CoreRpcException("wallet commit failed").reportsStorageFailure())
        assertTrue(CoreRpcException("db flush failed").reportsStorageFailure())
        assertTrue(IllegalStateException("disk write failed").reportsStorageFailure())
        assertTrue(IllegalStateException("storage error while saving").reportsStorageFailure())
    }

    @Test
    fun `ordinary wallet errors are not storage failures`() {
        assertFalse(IllegalStateException().reportsStorageFailure())
        assertFalse(IllegalStateException("wallet is locked").reportsStorageFailure())
        assertFalse(IllegalStateException("database is locked").reportsStorageFailure())
        assertFalse(CoreRpcException("Insufficient funds").reportsStorageFailure())
        assertFalse(OutputStreamFailure().reportsStorageFailure())
        assertFalse(IllegalStateException("disk").reportsStorageFailure())
    }

    @Test
    fun `wrapped storage failures and app write exceptions are storage failures`() {
        val wrapped = IllegalStateException("send failed", IOException("No space left on device"))
        assertTrue(wrapped.reportsStorageFailure())
        assertTrue(IOException("disk quota exceeded").reportsStorageFailure())
        assertTrue(ReceiveAddressWriteException().reportsStorageFailure())
        assertTrue(StorageFailureException("Could not save; storage may be full").reportsStorageFailure())
    }

    private class OutputStreamFailure : IOException("connection reset")
}
