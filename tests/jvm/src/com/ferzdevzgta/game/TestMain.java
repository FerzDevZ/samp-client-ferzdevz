package com.ferzdevzgta.game;

import com.ferzdevzgta.game.data.CacheDownloaderTest;
import com.ferzdevzgta.game.data.CacheManifestTest;
import com.ferzdevzgta.game.data.DataEndpointTest;
import com.ferzdevzgta.game.input.GamepadMapTest;
import com.ferzdevzgta.game.log.LogRotationTest;
import com.ferzdevzgta.game.log.SessionGuardTest;
import com.ferzdevzgta.game.servers.DeepLinkTest;
import com.ferzdevzgta.game.servers.GameConfigTest;
import com.ferzdevzgta.game.diag.ReportTest;
import com.ferzdevzgta.game.log.CrashHandlerTest;
import com.ferzdevzgta.game.media.ShotFileTest;
import com.ferzdevzgta.game.servers.ServerEndpointTest;
import com.ferzdevzgta.game.servers.ServerQueryTest;
import com.ferzdevzgta.game.servers.ServerListTest;
import com.ferzdevzgta.game.settings.IniFileTest;
import com.ferzdevzgta.game.settings.ProfileBackupTest;
import com.ferzdevzgta.game.ui.CommunityTest;
import com.ferzdevzgta.game.ui.LanguageTest;

/**
 * Runs every JVM test. No JUnit, no Gradle: the classes under test avoid Android
 * imports on purpose, so {@code bin/self-test.sh} can compile them with javac and
 * fail the build in a second instead of in a Gradle task.
 */
public final class TestMain {

    public static void main(String[] args) throws Exception {
        System.out.println("-- CacheManifest");
        CacheManifestTest.run();
        System.out.println("-- CacheDownloader");
        CacheDownloaderTest.run();
        System.out.println("-- DataEndpoint");
        DataEndpointTest.run();
        System.out.println("-- LogRotation");
        LogRotationTest.run();
        CrashHandlerTest.run();
        System.out.println("-- IniFile");
        IniFileTest.run();
        System.out.println("-- ServerEndpoint");
        ServerEndpointTest.run();
        System.out.println("-- DeepLink");
        DeepLinkTest.run();
        System.out.println("-- SessionGuard");
        SessionGuardTest.run();
        System.out.println("-- ShotFile");
        ShotFileTest.run();
        ReportTest.run();
        ServerQueryTest.run();
        System.out.println("-- ServerList");
        ServerListTest.run();
        System.out.println("-- GameConfig");
        GameConfigTest.run();
        System.out.println("-- Language");
        LanguageTest.run();
        CommunityTest.run();
        System.out.println("-- ProfileBackup");
        ProfileBackupTest.run();
        System.out.println("-- GamepadMap");
        GamepadMapTest.run();
        System.exit(Check.report());
    }
}
