package com.iiordanov.bVNC;

import android.app.Application;
import android.content.ContentResolver;
import android.net.Uri;

import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.MutableLiveData;

import com.undatech.remoteClientUi.R;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/** A selected document can be remote. Keep its stream and database helper off the UI thread. */
public final class FoldBackup extends AndroidViewModel {
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    public final MutableLiveData<String> result = new MutableLiveData<>();
    private boolean running;

    public FoldBackup(Application app) {
        super(app);
    }

    public boolean busy() {
        return running;
    }

    public void consume() {
        running = false;
        result.setValue(null);
    }

    public void start(Uri uri, boolean importing) {
        if (running) return;
        running = true;
        Application app = getApplication();
        worker.execute(() -> {
            try {
                ContentResolver resolver = app.getContentResolver();
                Database database = new Database(app);
                String message;
                try {
                    if (importing) {
                        FoldBackupData data;
                        try (InputStream input = resolver.openInputStream(uri)) {
                            data = FoldBackupData.read(app, input);
                        }
                        int count = data.restore(database.getWritableDatabase());
                        message = data.profileOnly() ? app.getString(R.string.fold_profile_loaded)
                                : app.getString(R.string.fold_backup_loaded, count);
                    } else {
                        try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                            if (out == null) throw new IOException("Missing output stream");
                            FoldBackupData.export(app, database.getReadableDatabase(), out);
                        }
                        message = app.getString(R.string.fold_backup_saved);
                    }
                } finally {
                    database.close();
                }
                result.postValue(message);
            } catch (Exception failure) {
                result.postValue(app.getString(importing
                        ? R.string.fold_backup_import_failed : R.string.fold_backup_export_failed));
            }
        });
    }
}
