package com.hsg.relay.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;
import java.util.TreeSet;

/** 全系统共享的非营业日日历；不归属于合作方或 C3 覆盖行。 */
@Service
public class SystemCalendarService {
    private static final String ID = "SYSTEM_CALENDAR";
    private final RoutingDocumentRepository documents;
    private final ObjectMapper json;

    public SystemCalendarService(RoutingDocumentRepository documents, ObjectMapper json) {
        this.documents = documents;
        this.json = json;
    }

    public record Calendar(long revision, List<LocalDate> dates, List<String> annualDates) {}
    public record Save(Long revision, List<LocalDate> dates, List<String> annualDates) {}
    private record Payload(List<LocalDate> dates, List<String> annualDates) {}

    public Calendar get() {
        return documents.findById(ID).map(this::decode).orElseGet(this::legacyCalendar);
    }

    @Transactional
    public Calendar save(Save input) {
        if (input == null || input.revision() == null || input.dates() == null || input.annualDates() == null)
            throw new IllegalArgumentException("配置版本、指定日期和每年重复日期必填");
        RoutingDocument current = documents.findById(ID).orElse(null);
        long revision = current == null ? 0 : current.revision;
        if (input.revision() != revision) throw new IllegalArgumentException("日历配置已更新，请刷新后重试");
        TreeSet<LocalDate> dates = new TreeSet<>();
        for (LocalDate date : input.dates()) {
            if (date == null) throw new IllegalArgumentException("指定日期不可为空");
            dates.add(date);
        }
        TreeSet<String> annual = new TreeSet<>();
        for (String value : input.annualDates()) {
            if (value == null || !value.matches("\\d{2}-\\d{2}"))
                throw new IllegalArgumentException("每年重复日期须为 MM-DD");
            try { MonthDay.parse("--" + value); }
            catch (DateTimeException ex) { throw new IllegalArgumentException("无效的每年重复日期：" + value); }
            annual.add(value);
        }
        try {
            String payload = json.writeValueAsString(new Payload(List.copyOf(dates), List.copyOf(annual)));
            documents.save(new RoutingDocument(ID, revision + 1, payload));
        } catch (Exception ex) {
            throw new IllegalStateException("日历保存失败", ex);
        }
        return get();
    }

    private Calendar decode(RoutingDocument document) {
        try {
            Payload payload = json.readValue(document.payload, Payload.class);
            return new Calendar(document.revision,
                    payload.dates() == null ? List.of() : List.copyOf(payload.dates()),
                    payload.annualDates() == null ? List.of() : List.copyOf(payload.annualDates()));
        } catch (Exception ex) {
            throw new IllegalStateException("系统日历配置损坏", ex);
        }
    }

    /** 首次迁移前把旧覆盖行里的日历取并集作为系统日历，避免迁移页面上线时已有节假日突然失效。 */
    private Calendar legacyCalendar() {
        TreeSet<LocalDate> dates = new TreeSet<>();
        TreeSet<String> annual = new TreeSet<>();
        documents.findById("CONFIG").ifPresent(config -> {
            try {
                var reaches = json.readTree(config.payload).path("reaches");
                for (var reach : reaches) {
                    for (var day : reach.path("holidays")) dates.add(LocalDate.parse(day.asText()));
                    for (var day : reach.path("annualHolidays")) annual.add(day.asText());
                }
            } catch (Exception ex) {
                throw new IllegalStateException("旧日历迁移读取失败", ex);
            }
        });
        return new Calendar(0, List.copyOf(dates), List.copyOf(annual));
    }
}
