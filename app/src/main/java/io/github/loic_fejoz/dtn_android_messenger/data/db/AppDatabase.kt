package io.github.loic_fejoz.dtn_android_messenger.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.loic_fejoz.dtn_android_messenger.data.dao.*
import io.github.loic_fejoz.dtn_android_messenger.data.model.*

class Converters {
    @TypeConverter
    fun toViewerType(value: String) = ViewerType.valueOf(value)

    @TypeConverter
    fun fromViewerType(value: ViewerType) = value.name

    @TypeConverter
    fun toBundleState(value: String) = BundleState.valueOf(value)

    @TypeConverter
    fun fromBundleState(value: BundleState) = value.name

    @TypeConverter
    fun toBpsecStatus(value: String) = BpsecStatus.valueOf(value)

    @TypeConverter
    fun fromBpsecStatus(value: BpsecStatus) = value.name

    @TypeConverter
    fun toTriggerType(value: String) = TriggerType.valueOf(value)

    @TypeConverter
    fun fromTriggerType(value: TriggerType) = value.name
}

@Database(
    entities = [
        LocalService::class,
        BundleRecord::class,
        BundleFragment::class,
        RoutingRule::class,
        ConvergenceProfile::class,
        BpsecKey::class,
        SystemLog::class,
        SenmlEntry::class,
        AtlasHeardEntry::class,
    ],
    version = 10,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun localServiceDao(): LocalServiceDao

    abstract fun bundleRecordDao(): BundleRecordDao

    abstract fun bundleFragmentDao(): BundleFragmentDao

    abstract fun routingRuleDao(): RoutingRuleDao

    abstract fun convergenceProfileDao(): ConvergenceProfileDao

    abstract fun bpsecKeyDao(): BpsecKeyDao

    abstract fun systemLogDao(): SystemLogDao

    abstract fun senmlEntryDao(): SenmlEntryDao

    abstract fun atlasHeardDao(): AtlasHeardDao

    companion object {
        val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE local_services ADD COLUMN isBroadcast INTEGER NOT NULL DEFAULT 0")
                }
            }

        val MIGRATION_4_5 =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `senml_entries` (
                            `serviceEid` TEXT NOT NULL,
                            `name` TEXT NOT NULL,
                            `customLabel` TEXT,
                            `value` TEXT NOT NULL,
                            `unit` TEXT NOT NULL,
                            `timestamp` INTEGER NOT NULL,
                            `displayOrder` INTEGER NOT NULL DEFAULT 0,
                            `isDeleted` INTEGER NOT NULL DEFAULT 0,
                            PRIMARY KEY(`serviceEid`, `name`)
                        )
                        """.trimIndent(),
                    )
                }
            }

        val MIGRATION_5_6 =
            object : Migration(5, 6) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE local_services ADD COLUMN isNotificationEnabled INTEGER NOT NULL DEFAULT 1")
                }
            }

        val MIGRATION_6_7 =
            object : Migration(6, 7) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE bundle_records ADD COLUMN hopLimit INTEGER NOT NULL DEFAULT 64")
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_bundle_records_sourceEid_creationTimestamp_sequenceNumber` " +
                            "ON `bundle_records` (`sourceEid`, `creationTimestamp`, `sequenceNumber`)",
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_bundle_records_state` ON `bundle_records` (`state`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_bundle_records_destinationEid` ON `bundle_records` (`destinationEid`)")
                }
            }

        val MIGRATION_7_8 =
            object : Migration(7, 8) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        DELETE FROM `bundle_records`
                        WHERE rowid NOT IN (
                            SELECT MIN(rowid)
                            FROM `bundle_records`
                            GROUP BY `sourceEid`, `creationTimestamp`, `sequenceNumber`
                        )
                        """.trimIndent(),
                    )
                    db.execSQL("DROP INDEX IF EXISTS `index_bundle_records_sourceEid_creationTimestamp_sequenceNumber`")
                    db.execSQL(
                        "CREATE UNIQUE INDEX IF NOT EXISTS `index_bundle_records_sourceEid_creationTimestamp_sequenceNumber` " +
                            "ON `bundle_records` (`sourceEid`, `creationTimestamp`, `sequenceNumber`)",
                    )
                }
            }

        val MIGRATION_8_9 =
            object : Migration(8, 9) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `fragmentOffset` INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `totalApplicationDataLength` INTEGER")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `previousNodeEid` TEXT")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `meshRoutingCbor` BLOB")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `sprayQuota` INTEGER")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `sprayMode` INTEGER")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `trebCbor` BLOB")
                    db.execSQL("ALTER TABLE `bundle_records` ADD COLUMN `deliveredPeersCsv` TEXT NOT NULL DEFAULT ''")

                    db.execSQL("DROP INDEX IF EXISTS `index_bundle_records_sourceEid_creationTimestamp_sequenceNumber`")
                    db.execSQL(
                        "CREATE UNIQUE INDEX IF NOT EXISTS `index_bundle_records_sourceEid_creationTimestamp_sequenceNumber_fragmentOffset` " +
                            "ON `bundle_records` (`sourceEid`, `creationTimestamp`, `sequenceNumber`, `fragmentOffset`)",
                    )

                    db.execSQL("ALTER TABLE `convergence_profiles` ADD COLUMN `claAliases` TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE `convergence_profiles` ADD COLUMN `csclMru` INTEGER NOT NULL DEFAULT 16384")

                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `bundle_fragments` (
                            `sourceEid` TEXT NOT NULL,
                            `creationTimestamp` INTEGER NOT NULL,
                            `sequenceNumber` INTEGER NOT NULL,
                            `fragmentOffset` INTEGER NOT NULL,
                            `totalApplicationDataLength` INTEGER NOT NULL,
                            `destinationEid` TEXT NOT NULL,
                            `lifetimeMs` INTEGER NOT NULL,
                            `payloadFilePath` TEXT NOT NULL,
                            `bpsecStatus` TEXT NOT NULL,
                            `hopCount` INTEGER NOT NULL,
                            `hopLimit` INTEGER NOT NULL,
                            `meshRoutingCbor` BLOB,
                            `trebCbor` BLOB,
                            PRIMARY KEY(`sourceEid`, `creationTimestamp`, `sequenceNumber`, `fragmentOffset`)
                        )
                        """.trimIndent(),
                    )
                }
            }

        val MIGRATION_9_10 =
            object : Migration(9, 10) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `atlas_heard` (
                            `claName` TEXT NOT NULL,
                            `callsignUpper` TEXT NOT NULL,
                            `callsign` TEXT NOT NULL,
                            `nodeId` TEXT,
                            `claType` TEXT NOT NULL,
                            `source` INTEGER NOT NULL,
                            `verified` INTEGER NOT NULL DEFAULT 0,
                            `firstSeenMs` INTEGER NOT NULL,
                            `lastSeenMs` INTEGER NOT NULL,
                            `heardCount` INTEGER NOT NULL DEFAULT 1,
                            `snrDb` REAL,
                            `freqHz` INTEGER,
                            `bwHz` INTEGER,
                            `grid` TEXT,
                            `lat` REAL,
                            `lon` REAL,
                            `altM` REAL,
                            `mode` TEXT,
                            PRIMARY KEY(`claName`, `callsignUpper`)
                        )
                        """.trimIndent(),
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_atlas_heard_lastSeenMs` ON `atlas_heard` (`lastSeenMs`)")
                }
            }
    }
}
