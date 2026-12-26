package org.aralozkaya.weardo.shared.data.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        TaskEntity::class,
        ReminderEntity::class,
        CalDavDirectoryEntity::class,
        PendingMutationEntity::class,
    ],
    version = 3,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
    exportSchema = true,
)
@TypeConverters(WearDoTypeConverters::class)
abstract class WearDoDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao
    abstract fun directoryDao(): DirectoryDao
    abstract fun pendingMutationDao(): PendingMutationDao
}
