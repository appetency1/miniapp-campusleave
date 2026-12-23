package com.campusleave.student;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Haversine 距离计算的单元测试（销假定位校验的基础）。
 *
 * <p>用「1 个纬度 ≈ 111.2 km」这条可手算的事实来断言，不依赖具体地标数据。
 */
class GeoUtilTest {

    @Test
    void samePointIsZero() {
        assertEquals(0.0, GeoUtil.distanceMeters(30.0, 120.0, 30.0, 120.0), 1e-6);
    }

    @Test
    void oneDegreeOfLatitudeIsAbout111Km() {
        double d = GeoUtil.distanceMeters(30.0, 120.0, 31.0, 120.0);
        assertTrue(d > 110_000 && d < 112_000, "实际 " + d);
    }

    @Test
    void oneThousandthDegreeIsAbout111Meters() {
        double d = GeoUtil.distanceMeters(30.0, 120.0, 30.001, 120.0);
        assertTrue(d > 100 && d < 120, "实际 " + d);
    }

    @Test
    void distanceIsSymmetric() {
        double a = GeoUtil.distanceMeters(30.27, 120.15, 30.28, 120.16);
        double b = GeoUtil.distanceMeters(30.28, 120.16, 30.27, 120.15);
        assertEquals(a, b, 1e-6);
    }

    @Test
    void longitudeDegreeShrinksWithLatitude() {
        // 北纬 60 度处 1 经度约为赤道的一半（cos 60° = 0.5）
        double atEquator = GeoUtil.distanceMeters(0.0, 120.0, 0.0, 121.0);
        double at60 = GeoUtil.distanceMeters(60.0, 120.0, 60.0, 121.0);
        assertTrue(at60 < atEquator * 0.55 && at60 > atEquator * 0.45,
                "赤道=" + atEquator + " 北纬60=" + at60);
    }

    @Test
    void coordinateValidation() {
        assertTrue(GeoUtil.isValid(30.0, 120.0));
        assertTrue(GeoUtil.isValid(-90.0, 180.0));
        assertFalse(GeoUtil.isValid(91.0, 120.0));
        assertFalse(GeoUtil.isValid(30.0, 181.0));
        // 定位失败时常见兜底值 (0,0)，不能当成有效坐标
        assertFalse(GeoUtil.isValid(0.0, 0.0));
    }
}
