package top.rootu.dddplayer.disc;

import android.graphics.Bitmap;
import android.net.Uri;
import top.rootu.dddplayer.disc.IDiscMenuListener;

/** The menu of a disc in the process of DiscMenuService, see DiscMenuEngine. */
interface IDiscMenu {
    /** Returns at once. Once in the life of the process: the second time it ends. */
    void open(in Uri disc, String language, String country, IDiscMenuListener listener);
    /** Once more, after Java has been installed. */
    oneway void start();
    oneway void key(int code);
    oneway void topMenu();
    oneway void click(int x, int y);
    oneway void filmDone();
    /** Finds the main film ahead, so that it opens at once. */
    oneway void findFilm();
    void drained(int part);
    /** Null at the end of the part, empty if nothing came in a short while. */
    byte[] read(int part, int length);
    /** Null before the menu is drawn for the first time. */
    Bitmap picture(boolean withBackground);
}
