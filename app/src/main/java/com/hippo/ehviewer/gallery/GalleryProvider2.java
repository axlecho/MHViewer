/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.ehviewer.gallery;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.hippo.glgallery.GalleryProvider;
import com.hippo.glview.image.ImageWrapper;
import com.hippo.unifile.UniFile;

public abstract class GalleryProvider2 extends GalleryProvider {

    // With dot
    public static final String[] SUPPORT_IMAGE_EXTENSIONS = {
            ".jpg", // Joint Photographic Experts Group
            ".jpeg",
            ".png", // Portable Network Graphics
            ".gif", // Graphics Interchange Format
    };

    public interface OnPageImageListener {
        void onDataChanged();
        void onDataChanged(int index);
        void onPageWait(int index);
        void onPagePercent(int index, float percent);
        void onPageSucceed(int index, ImageWrapper image);
        void onPageFailed(int index, String error);
    }

    private volatile OnPageImageListener mOnPageImageListener;

    public void setOnPageImageListener(@Nullable OnPageImageListener listener) {
        mOnPageImageListener = listener;
    }

    @Override
    public void notifyDataChanged() {
        OnPageImageListener listener = mOnPageImageListener;
        if (listener != null) {
            listener.onDataChanged();
        } else {
            super.notifyDataChanged();
        }
    }

    @Override
    public void notifyDataChanged(int index) {
        OnPageImageListener listener = mOnPageImageListener;
        if (listener != null) {
            listener.onDataChanged(index);
        } else {
            super.notifyDataChanged(index);
        }
    }

    @Override
    public void notifyPageWait(int index) {
        OnPageImageListener listener = mOnPageImageListener;
        if (listener != null) {
            listener.onPageWait(index);
        } else {
            super.notifyPageWait(index);
        }
    }

    @Override
    public void notifyPagePercent(int index, float percent) {
        OnPageImageListener listener = mOnPageImageListener;
        if (listener != null) {
            listener.onPagePercent(index, percent);
        } else {
            super.notifyPagePercent(index, percent);
        }
    }

    @Override
    public void notifyPageSucceed(int index, ImageWrapper image) {
        OnPageImageListener listener = mOnPageImageListener;
        if (listener != null) {
            listener.onPageSucceed(index, image);
        } else {
            super.notifyPageSucceed(index, image);
        }
    }

    @Override
    public void notifyPageFailed(int index, String error) {
        OnPageImageListener listener = mOnPageImageListener;
        if (listener != null) {
            listener.onPageFailed(index, error);
        } else {
            super.notifyPageFailed(index, error);
        }
    }

    public int getStartPage() {
        return 0;
    }

    public void putStartPage(int page) {}

    /**
     * @return without extension
     */
    @NonNull
    public abstract String getImageFilename(int index);

    public abstract boolean save(int index, @NonNull UniFile file);

    /**
     * @param filename without extension
     */
    @Nullable
    public abstract UniFile save(int index, @NonNull UniFile dir, @NonNull String filename);
}
