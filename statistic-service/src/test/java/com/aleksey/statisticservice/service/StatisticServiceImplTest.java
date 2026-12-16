package com.aleksey.statisticservice.service;

import com.aleksey.statisticservice.kafka.model.StatisticModel;
import com.aleksey.statisticservice.repository.StatisticDao;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StatisticServiceImplTest {

    @Mock
    private StatisticDao statisticDao;

    @InjectMocks
    private StatisticServiceImpl statisticService;

    @Test
    void saveStatisticBatch_WhenValidList_ShouldSaveBatchOnce() {
        List<StatisticModel> batch = List.of(createModel(UUID.randomUUID()), createModel(UUID.randomUUID()));

        statisticService.saveStatisticBatch(batch);

        verify(statisticDao, times(1)).saveBatch(batch);
        verify(statisticDao, never()).save(any());
    }

    @Test
    void saveStatisticBatch_WhenInfrastructureFailure_ShouldRethrowForRetryTopic() {
        List<StatisticModel> batch = List.of(createModel(UUID.randomUUID()));
        doThrow(new DataAccessResourceFailureException("ClickHouse connection refused"))
                .when(statisticDao).saveBatch(batch);

        assertThatThrownBy(() -> statisticService.saveStatisticBatch(batch))
                .isInstanceOf(DataAccessResourceFailureException.class);

        verify(statisticDao, never()).save(any());
    }

    @Test
    void saveStatisticBatch_WhenDataIntegrityViolation_ShouldFallbackRowByRowAndRethrowPoisonPillForDlq() {
        StatisticModel validModel = createModel(UUID.randomUUID());
        StatisticModel poisonModel = createModel(UUID.randomUUID());
        List<StatisticModel> batch = List.of(validModel, poisonModel);

        doThrow(new DataIntegrityViolationException("Batch constraint error"))
                .when(statisticDao).saveBatch(batch);
        doNothing().when(statisticDao).save(validModel);
        doThrow(new DataIntegrityViolationException("Invalid data in poison record"))
                .when(statisticDao).save(poisonModel);

        assertThatThrownBy(() -> statisticService.saveStatisticBatch(batch))
                .isInstanceOf(DataIntegrityViolationException.class);

        verify(statisticDao).save(validModel);
        verify(statisticDao).save(poisonModel);
    }

    @Test
    void saveStatisticBatch_WhenEmpty_ShouldDoNothing() {
        statisticService.saveStatisticBatch(List.of());

        verifyNoInteractions(statisticDao);
    }

    private StatisticModel createModel(UUID eventId) {
        return new StatisticModel(
                eventId,
                UUID.randomUUID(),
                1L,
                10L,
                "Moscow",
                List.of(1L),
                1,
                LocalDate.now(),
                LocalDate.now().plusDays(2),
                2,
                BigDecimal.valueOf(5000),
                LocalDateTime.now().toString()
        );
    }
}
