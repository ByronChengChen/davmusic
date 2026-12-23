package com.byron.davmusic;

import static org.junit.Assert.*;

import android.app.AlertDialog;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LyricsPathDialogTest {
    @After public void resetPlayer() throws Exception {
        Field singleton = MusicPlayer.class.getDeclaredField("instance");
        singleton.setAccessible(true);
        singleton.set(null, null);
    }

    @Test public void pathDialogUsesCurrentTrackAndPreservesDecodedPath() throws Exception {
        LyricsActivity activity = Robolectric.buildActivity(LyricsActivity.class).get();
        activity.setTheme(R.style.Theme_DavMusic);
        MusicPlayer player = MusicPlayer.getInstance(RuntimeEnvironment.getApplication());
        Field playerField = LyricsActivity.class.getDeclaredField("player");
        playerField.setAccessible(true);
        playerField.set(activity, player);
        WebDAVFile first = track("旧服务器", "old/song.mp3");
        WebDAVFile current = track("音乐库", "music/中文+A%20/火花.mp3");
        player.setPlaylist(Arrays.asList(first, current), 0);
        player.setPlaylist(Arrays.asList(first, current), 1);
        Method show = LyricsActivity.class.getDeclaredMethod("showTrackPathDialog");
        show.setAccessible(true);
        show.invoke(activity);
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog);
        assertEquals("歌曲路径", Shadows.shadowOf(dialog).getTitle().toString());
        TextView message = dialog.findViewById(android.R.id.message);
        assertEquals("服务器：音乐库\n\n/music/中文+A%20/火花.mp3", message.getText().toString());
        assertTrue(message.isTextSelectable());
        assertSame(current, player.getCurrentTrack());
        assertFalse(player.isPlaying());
        dialog.dismiss();
    }

    private WebDAVFile track(String owner, String path) {
        WebDAVFile file = new WebDAVFile();
        file.setServerId(owner);
        file.setServerName(owner);
        file.setRelativePath(path);
        file.setHref("https://example.invalid/private?token=do-not-display");
        file.setDisplayName("火花.mp3");
        return file;
    }
}
