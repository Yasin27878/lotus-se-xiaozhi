package android.view;
import android.content.Context;
import android.graphics.drawable.Drawable;
public class View {
    public interface OnClickListener {
        void onClick(View v);
    }
    public View(Context context) {}
    public void setBackground(Drawable background) {}
    public void setBackgroundColor(int color) {}
    public void setPadding(int left, int top, int right, int bottom) {}
    public void setOnClickListener(OnClickListener l) {}
    public void setLayoutParams(ViewGroup.LayoutParams params) {}
}
