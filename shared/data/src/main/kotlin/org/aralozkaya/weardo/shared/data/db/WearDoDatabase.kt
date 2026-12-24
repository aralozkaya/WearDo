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
    version = 2,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
    exportSchema = true,
)
@TypeConverters(WearDoTypeConverters::class)
abstract class WearDoDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao
    abstract fun directoryDao(): DirectoryDao
    abstract fun pendingMutationDao(): PendingMutationDao
}
