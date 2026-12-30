package dev.vmn.coverlauncher;

import android.content.Context;
import android.view.MotionEvent;
import android.widget.HorizontalScrollView;

/** Horizontal container that always settles exactly on a page boundary. */
final class Pager extends HorizontalScrollView {
    interface OnPageChange {
        void onPage(int page);
    }

    private static final int FLING_MIN_VELOCITY = 400;

    private int pageWidth;
    private int pageCount = 1;
    private int page;
    private boolean snap; // pages were rebuilt: jump to the current one in the next layout, before it is drawn
    private boolean flung;
    private OnPageChange listener;

    Pager(Context c, int firstPage) {
        super(c);
        page = firstPage;
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
    }

    /** Call after replacing the page views; stays on the current page. */
    void setPages(int width, int count) {
        pageWidth = width;
        pageCount = Math.max(1, count);
        page = clamp(page);
        snap = true;
        requestLayout();
    }

    void setOnPageChange(OnPageChange l) {
        listener = l;
    }

    int page() {
        return page;
    }

    void goTo(int p) {
        // A stopped activity gets no layout, so a rebuild may still be pending when Home brings it back.
        if (snap) setPage(clamp(p));
        else smoothScrollTo(clamp(p) * pageWidth, 0);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (!snap) return;
        snap = false;
        scrollTo(page * pageWidth, 0);
    }

    @Override
    public void fling(int velocityX) {
        flung = true;
        settle(velocityX);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        boolean handled = super.onTouchEvent(e);
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            if (!flung) settle(0);
            flung = false;
        }
        return handled;
    }

    @Override
    protected void onScrollChanged(int l, int t, int ol, int ot) {
        super.onScrollChanged(l, t, ol, ot);
        if (pageWidth == 0) return;
        setPage(clamp(Math.round((float) l / pageWidth)));
    }

    private void setPage(int p) {
        if (p == page) return;
        page = p;
        if (listener != null) listener.onPage(p);
    }

    private void settle(int velocityX) {
        if (pageWidth == 0) return;
        float pos = (float) getScrollX() / pageWidth;
        int target = velocityX > FLING_MIN_VELOCITY ? (int) Math.floor(pos) + 1
                : velocityX < -FLING_MIN_VELOCITY ? (int) Math.ceil(pos) - 1
                : Math.round(pos);
        smoothScrollTo(clamp(target) * pageWidth, 0);
    }

    private int clamp(int p) {
        return Math.max(0, Math.min(pageCount - 1, p));
    }
}
