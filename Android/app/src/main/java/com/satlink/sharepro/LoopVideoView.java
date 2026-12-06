package com.satlink.sharepro;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.TextureView;

/** فيديو صغير يتكرر بدون صوت (أيقونة متحركة بصف الإرسال). */
public class LoopVideoView extends TextureView implements TextureView.SurfaceTextureListener {
    private final int rawRes;
    private MediaPlayer player;
    private Surface surface;

    public LoopVideoView(Context context, int rawRes) {
        super(context);
        this.rawRes = rawRes;
        setSurfaceTextureListener(this);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        try {
            player = MediaPlayer.create(getContext(), rawRes);
            if (player == null) return;
            surface = new Surface(texture);
            player.setSurface(surface);
            player.setLooping(true);
            player.setVolume(0f, 0f);
            player.start();
        } catch (Exception e) {
            release();
        }
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        release();
        return true;
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}

    private void release() {
        try { if (player != null) player.release(); } catch (Exception ignored) {}
        player = null;
        try { if (surface != null) surface.release(); } catch (Exception ignored) {}
        surface = null;
    }
}
