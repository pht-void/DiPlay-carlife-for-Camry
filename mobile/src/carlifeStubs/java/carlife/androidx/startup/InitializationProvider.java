package carlife.androidx.startup;

import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

public class InitializationProvider extends android.content.ContentProvider {
    @Override public native boolean onCreate();
    @Override public native Cursor query(Uri uri, String[] columns, String selection, String[] args, String order);
    @Override public native String getType(Uri uri);
    @Override public native Uri insert(Uri uri, ContentValues values);
    @Override public native int delete(Uri uri, String selection, String[] args);
    @Override public native int update(Uri uri, ContentValues values, String selection, String[] args);
}
