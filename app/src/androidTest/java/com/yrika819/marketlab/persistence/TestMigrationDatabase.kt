package com.yrika819.marketlab.persistence

import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "migration_test_metadata")
data class MigrationTestMetadata(@PrimaryKey val id: Int)

@Database(entities = [LedgerCheckpointEntity::class, LedgerJournalEntity::class, LedgerInputEntity::class, MigrationTestMetadata::class], version = 2, exportSchema = false)
abstract class TestMigrationDatabase : RoomDatabase() {
    abstract fun ledgerDao(): VirtualLedgerDao
}

val TEST_MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `migration_test_metadata` (`id` INTEGER NOT NULL, PRIMARY KEY(`id`))")
    }
}
