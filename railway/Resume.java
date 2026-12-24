package railway;

import com.sismics.docs.core.event.FileUpdatedAsyncEvent;
import com.sismics.docs.core.model.context.AppContext;
import com.sismics.docs.core.util.DirectoryUtil;
import com.sismics.docs.core.util.EncryptionUtil;
import com.sismics.docs.core.util.FileUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Added by the Railway template (two-workspaces/teedy); not part of Teedy. Teedy keeps the list of
 * files whose text it still has to read in memory only, so a redeploy or a restart in the middle
 * leaves files that no search finds. This gives the files of the last week that have no text yet
 * back to Teedy at start, each at most three times, so that a file that stops Teedy can't do so forever.
 */
class Resume {
    static void start(Connection db) throws Exception {
        List<String[]> files = new ArrayList<>();
        try (PreparedStatement statement = db.prepareStatement("""
                select f.FIL_ID_C, d.DOC_LANGUAGE_C, u.USE_PRIVATEKEY_C, u.USE_ID_C from T_FILE f
                join T_DOCUMENT d on d.DOC_ID_C = f.FIL_IDDOC_C and d.DOC_DELETEDATE_D is null
                join T_USER u on u.USE_ID_C = f.FIL_IDUSER_C
                left join RAILWAY_STATE s on s.NAME = 'read ' || f.FIL_ID_C
                where f.FIL_CONTENT_C is null and f.FIL_DELETEDATE_D is null
                and f.FIL_CREATEDATE_D > now() - interval '7 days'
                and f.FIL_MIMETYPE_C not like 'video/%' and f.FIL_MIMETYPE_C not in ('application/octet-stream', 'application/zip')
                and coalesce(s.VALUE, '') <> 'xxx' order by f.FIL_CREATEDATE_D"""); ResultSet row = statement.executeQuery()) {
            while (row.next()) {
                files.add(new String[]{row.getString(1), row.getString(2), row.getString(3), row.getString(4)});
            }
        }
        if (files.isEmpty()) {
            return;
        }
        try (PreparedStatement statement = db.prepareStatement("insert into RAILWAY_STATE (NAME, VALUE) values ('read ' || ?, 'x') "
                + "on conflict (NAME) do update set VALUE = RAILWAY_STATE.VALUE || 'x'")) {
            for (String[] file : files) {
                statement.setString(1, file[0]);
                statement.executeUpdate();
            }
        }
        System.out.println("railway: reading the text of " + files.size() + " file(s) left from before the restart");
        Thread thread = new Thread(() -> files.forEach(Resume::read), "railway-resume");
        thread.setDaemon(true);
        thread.start();
    }

    private static void read(String[] file) {
        try {
            FileUpdatedAsyncEvent event = new FileUpdatedAsyncEvent();
            event.setFileId(file[0]);
            event.setLanguage(file[1]);
            event.setUserId(file[3]);
            event.setUnencryptedFile(EncryptionUtil.decryptFile(DirectoryUtil.getStorageDirectory().resolve(file[0]), file[2]));
            FileUtil.startProcessingFile(file[0]);
            AppContext.getInstance().getAsyncEventBus().post(event);
        } catch (Exception e) {
            System.out.println("railway: file " + file[0] + " can't be read again: " + e);
        }
    }
}
