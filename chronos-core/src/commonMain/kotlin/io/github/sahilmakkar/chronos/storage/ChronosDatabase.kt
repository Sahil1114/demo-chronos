package io.github.sahilmakkar.chronos.storage

import androidx.room3.ConstructedBy
import androidx.room3.Database
import androidx.room3.RoomDatabase
import androidx.room3.RoomDatabaseConstructor
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Room database definition for Chronos persistent task records.
 */
@Database(
    entities = [TaskEntity::class, TaskTagEntity::class, TaskDependencyEntity::class],
    version = 4
)
@ConstructedBy(ChronosDatabaseConstructor::class)
internal abstract class ChronosDatabase : RoomDatabase() {

    /**
     * Returns the [TaskDao] for performing persistent queries and mutations.
     */
    abstract fun taskDao(): TaskDao

    companion object {
        val MIGRATION_1_2: Migration =
            object : Migration(1, 2) {
                override suspend fun migrate(connection: SQLiteConnection) {
                    connection.execSQL(
                        "ALTER TABLE `tasks` ADD COLUMN `inputMergerId` TEXT NOT NULL DEFAULT 'OVERWRITING'"
                    )
                    connection.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_tasks_state_scheduledAt` ON `tasks` (`state`, `scheduledAt`)"
                    )
                }
            }

        val MIGRATION_2_3: Migration =
            object : Migration(2, 3) {
                override suspend fun migrate(connection: SQLiteConnection) {
                    connection.execSQL(
                        "ALTER TABLE `tasks` ADD COLUMN `initialDelayMs` INTEGER NOT NULL DEFAULT 0"
                    )
                }
            }

        val MIGRATION_3_4: Migration =
            object : Migration(3, 4) {
                override suspend fun migrate(connection: SQLiteConnection) {
                    connection.execSQL(
                        "ALTER TABLE `tasks` ADD COLUMN `finishedAt` INTEGER DEFAULT NULL"
                    )
                }
            }
    }
}

/**
 * Platform constructor expect object required by Room KMP for database instantiation.
 */
@Suppress("NO_ACTUAL_FOR_EXPECT")
internal expect object ChronosDatabaseConstructor : RoomDatabaseConstructor<ChronosDatabase> {
    override fun initialize(): ChronosDatabase
}
