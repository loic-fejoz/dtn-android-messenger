package io.github.loic_fejoz.dtn_android_messenger.di

import androidx.room.Room
import io.github.loic_fejoz.dtn_android_messenger.data.db.AppDatabase
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val appModule =
    module {
        single {
            Room.databaseBuilder(
                androidContext(),
                AppDatabase::class.java,
                "dtn_messenger_database",
            )
                .addMigrations(
                    AppDatabase.MIGRATION_3_4,
                    AppDatabase.MIGRATION_4_5,
                    AppDatabase.MIGRATION_5_6,
                    AppDatabase.MIGRATION_6_7,
                    AppDatabase.MIGRATION_7_8,
                    AppDatabase.MIGRATION_8_9,
                    AppDatabase.MIGRATION_9_10,
                )
                .build()
        }

        single { get<AppDatabase>().localServiceDao() }
        single { get<AppDatabase>().bundleRecordDao() }
        single { get<AppDatabase>().bundleFragmentDao() }
        single { get<AppDatabase>().routingRuleDao() }
        single { get<AppDatabase>().convergenceProfileDao() }
        single { get<AppDatabase>().bpsecKeyDao() }
        single { get<AppDatabase>().systemLogDao() }
        single { get<AppDatabase>().senmlEntryDao() }
        single { get<AppDatabase>().atlasHeardDao() }
        single<io.github.loic_fejoz.dtn_android_messenger.util.TimeProvider> { io.github.loic_fejoz.dtn_android_messenger.util.SystemTimeProvider }
        single {
            io.github.loic_fejoz.dtn_android_messenger.data.repository.BundleOutboxRepository(
                androidContext(),
                get(),
                get(),
            )
        }
    }
