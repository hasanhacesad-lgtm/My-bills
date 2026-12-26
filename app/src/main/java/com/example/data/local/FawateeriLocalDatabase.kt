package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Canonical on-device Room database for Fawateeri.
 *
 * Durability & safety invariants:
 * - `exportSchema = true` exports version 1 JSON to `app/schemas/.../1.json`.
 * - NEVER enables `fallbackToDestructiveMigration()` so local user financial records are never silently wiped.
 * - NEVER enables `allowMainThreadQueries()` in production.
 * - All records are strictly partitioned by `workspaceId` (stable Guest workspace vs Account UID workspace).
 */
@Database(
    entities = [
        AppWorkspaceChoiceEntity::class,
        LocalWorkspaceEntity::class,
        LocalInvoiceEntity::class,
        LocalInvoiceLineItemEntity::class,
        LocalIncomeEntity::class,
        LocalReceiptEntity::class,
        LocalOutboxOperationEntity::class,
        LocalDraftEntity::class,
        LocalGuestTransferBatchEntity::class,
        LocalGuestTransferItemEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class FawateeriLocalDatabase : RoomDatabase() {

    abstract fun localLedgerDao(): LocalLedgerDao

    companion object {
        const val DATABASE_NAME = "fawateeri_local.db"

        @Volatile
        private var instance: FawateeriLocalDatabase? = null

        fun getInstance(context: Context): FawateeriLocalDatabase {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    FawateeriLocalDatabase::class.java,
                    DATABASE_NAME,
                ).build().also { instance = it }
            }
        }

        internal fun openFileDatabaseForTest(
            context: Context,
            databaseName: String,
        ): FawateeriLocalDatabase = Room.databaseBuilder(
            context.applicationContext,
            FawateeriLocalDatabase::class.java,
            databaseName,
        ).build()

        internal fun openInMemoryForTest(
            context: Context,
        ): FawateeriLocalDatabase = Room.inMemoryDatabaseBuilder(
            context.applicationContext,
            FawateeriLocalDatabase::class.java,
        ).build()
    }
}
