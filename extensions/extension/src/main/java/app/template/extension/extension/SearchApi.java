package app.template.extension.extension;

import com.bytedance.retrofit2.b;
import com.bytedance.retrofit2.c.e;
import com.bytedance.retrofit2.c.g;
import com.bytedance.retrofit2.c.t;
import com.bytedance.retrofit2.c.z;

/** Video search through the app's signed Retrofit stack. UNVERIFIED on a device. */
public interface SearchApi {
    @t(a = "/aweme/v1/search/item/")
    @g
    b<String> search(@e(a = "keyword") String keyword, @z(a = "count") int count);
}
