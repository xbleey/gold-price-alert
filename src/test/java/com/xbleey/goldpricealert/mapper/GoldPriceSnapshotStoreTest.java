package com.xbleey.goldpricealert.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.repository.MyBatisPlusGoldPriceSnapshotStore;
import com.xbleey.goldpricealert.support.InMemoryGoldPriceSnapshotStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldPriceSnapshotStoreTest {

    @Test
    void supportsCrudOperations() {
        InMemoryGoldPriceSnapshotStore store = new InMemoryGoldPriceSnapshotStore();
        Instant time1 = Instant.parse("2026-01-05T12:00:00Z");
        Instant time2 = Instant.parse("2026-01-05T12:01:00Z");

        GoldPriceSnapshot created = snapshot(time1, "1900.00");
        store.save(created);

        assertThat(created.getId()).isNotNull();
        assertThat(store.findAllAsc()).hasSize(1);

        GoldPriceSnapshot updated = snapshot(time2, "1910.00");
        updated.setId(created.getId());
        store.update(updated);

        GoldPriceSnapshot fetched = store.findSnapshotAtOrBefore(time2).orElse(null);
        assertThat(fetched).isNotNull();
        assertThat(fetched.getFetchedAt()).isEqualTo(time2);
        assertThat(fetched.price()).isEqualByComparingTo("1910.00");

        store.deleteById(created.getId());
        assertThat(store.findAllAsc()).isEmpty();
    }

    @Test
    void returnsRecentSnapshotsInDescOrderWithLimit() {
        InMemoryGoldPriceSnapshotStore store = new InMemoryGoldPriceSnapshotStore();
        Instant base = Instant.parse("2026-01-05T12:00:00Z");

        store.save(snapshot(base.minusSeconds(2), "1900.00"));
        store.save(snapshot(base.minusSeconds(1), "1901.00"));
        store.save(snapshot(base, "1902.00"));

        List<GoldPriceSnapshot> recent = store.findRecentDesc(2);

        assertThat(recent).hasSize(2);
        assertThat(recent.get(0).getFetchedAt()).isEqualTo(base);
        assertThat(recent.get(1).getFetchedAt()).isEqualTo(base.minusSeconds(1));
    }

    @Test
    void myBatisStoreOrdersWithIdTieBreakerAndDeletesOlderThan() {
        initTableInfo();
        GoldPriceSnapshotMapper mapper = mock(GoldPriceSnapshotMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.delete(any())).thenReturn(3);
        MyBatisPlusGoldPriceSnapshotStore store = new MyBatisPlusGoldPriceSnapshotStore(mapper);
        Instant cutoff = Instant.parse("2026-01-01T00:00:00Z");

        store.findRecentDesc(10);
        ArgumentCaptor<LambdaQueryWrapper<GoldPriceSnapshot>> selectCaptor = wrapperCaptor();
        verify(mapper).selectList(selectCaptor.capture());
        assertThat(selectCaptor.getValue().getSqlSegment())
                .contains("ORDER BY fetched_at DESC,id DESC")
                .contains("limit 10");

        int deleted = store.deleteOlderThan(cutoff);
        assertThat(deleted).isEqualTo(3);
        ArgumentCaptor<LambdaQueryWrapper<GoldPriceSnapshot>> deleteCaptor = wrapperCaptor();
        verify(mapper).delete(deleteCaptor.capture());
        assertThat(deleteCaptor.getValue().getSqlSegment()).contains("fetched_at");
        assertThat(deleteCaptor.getValue().getParamNameValuePairs()).containsValue(cutoff);
    }

    private void initTableInfo() {
        if (TableInfoHelper.getTableInfo(GoldPriceSnapshot.class) != null) {
            return;
        }
        Configuration configuration = new Configuration();
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, GoldPriceSnapshot.class);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<LambdaQueryWrapper<GoldPriceSnapshot>> wrapperCaptor() {
        return ArgumentCaptor.forClass((Class<LambdaQueryWrapper<GoldPriceSnapshot>>) (Class<?>) LambdaQueryWrapper.class);
    }

    private static GoldPriceSnapshot snapshot(Instant time, String price) {
        GoldApiResponse response = new GoldApiResponse(
                "gold",
                new BigDecimal(price),
                "XAU",
                time,
                time.toString()
        );
        return new GoldPriceSnapshot(time, response);
    }
}
