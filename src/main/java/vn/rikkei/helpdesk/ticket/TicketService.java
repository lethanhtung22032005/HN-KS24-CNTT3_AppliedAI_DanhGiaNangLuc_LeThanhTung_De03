package vn.rikkei.helpdesk.ticket;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.helpdesk.common.BadRequestException;
import vn.rikkei.helpdesk.common.BusinessException;
import vn.rikkei.helpdesk.common.PageResponse;
import vn.rikkei.helpdesk.common.ResourceNotFoundException;

@Service
@Transactional
public class TicketService {

    /** Các bước chuyển trạng thái được phép. */
    static final Map<String, List<String>> CHUYEN = Map.of(
            "OPEN", List.of("IN_PROGRESS"),
            "IN_PROGRESS", List.of("RESOLVED"),
            "RESOLVED", List.of("CLOSED", "IN_PROGRESS"),
            "CLOSED", List.of());

    /** Số giờ SLA tối đa theo mức ưu tiên. */
    static final Map<String, Long> SLA_HOURS = Map.of(
            "URGENT", 4L, "HIGH", 24L, "MEDIUM", 72L, "LOW", 168L);

    static final Set<String> STATUSES = Set.of("OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED");
    static final Set<String> PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "URGENT");

    private final TicketRepository ticketRepository;

    public TicketService(TicketRepository ticketRepository) {
        this.ticketRepository = ticketRepository;
    }

    @Transactional(readOnly = true)
    public PageResponse<TicketResponse> search(String status, String priority, int page, int size) {
        if (page < 0 || size < 1 || size > 50) {
            throw new BadRequestException("page phải >= 0, size từ 1 đến 50");
        }
        status = normalizeFilter(status);
        priority = normalizeFilter(priority);
        if (status != null && !STATUSES.contains(status)) {
            throw new BadRequestException("status không hợp lệ");
        }
        if (priority != null && !PRIORITIES.contains(priority)) {
            throw new BadRequestException("priority không hợp lệ");
        }
        PageRequest p = PageRequest.of(page, size, Sort.by("createdAt").descending().and(Sort.by("id").descending()));
        return PageResponse.from(ticketRepository.search(status, priority, p).map(TicketResponse::from));
    }

    private String normalizeFilter(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    @Transactional(readOnly = true)
    public TicketResponse getById(Long id) {
        return TicketResponse.from(tim(id));
    }

    public TicketResponse create(CreateTicketRequest req) {
        Ticket t = new Ticket();
        t.setCustomerEmail(req.customerEmail().trim().toLowerCase());
        t.setSubject(req.subject().trim());
        t.setBody(req.body().trim());
        t.setPriority(req.priority() == null ? "MEDIUM" : req.priority());
        t.setStatus("OPEN");
        t.setCreatedAt(LocalDateTime.now().withNano(0));
        return TicketResponse.from(ticketRepository.save(t));
    }

    public TicketResponse changeStatus(Long id, String moi) {
        Ticket t = tim(id);
        if (!CHUYEN.getOrDefault(t.getStatus(), List.of()).contains(moi)) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "Không chuyển được từ " + t.getStatus() + " sang " + moi);
        }
        t.setStatus(moi);
        if (moi.equals("RESOLVED")) {
            t.setResolvedAt(LocalDateTime.now().withNano(0));
        }
        if (moi.equals("IN_PROGRESS")) {
            t.setResolvedAt(null);
        }
        return TicketResponse.from(t);
    }

    public TicketResponse assign(Long id, String assignee) {
        Ticket t = tim(id);
        if (!"OPEN".equals(t.getStatus()) && !"IN_PROGRESS".equals(t.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_STATE",
                    "Chỉ phân công được yêu cầu đang OPEN hoặc IN_PROGRESS");
        }
        t.setAssignee(assignee.trim().toLowerCase(Locale.ROOT));
        if ("OPEN".equals(t.getStatus())) {
            t.setStatus("IN_PROGRESS");
        }
        return TicketResponse.from(t);
    }

    @Transactional(readOnly = true)
    public List<SlaBreachResponse> slaBreaches() {
        LocalDateTime now = LocalDateTime.now();
        List<SlaBreachResponse> result = new ArrayList<>();
        for (Ticket t : ticketRepository.findByStatusIn(List.of("OPEN", "IN_PROGRESS"))) {
            Long slaHours = SLA_HOURS.get(t.getPriority());
            if (slaHours == null) {
                continue;
            }
            long hoursOpen = Math.max(0L, ChronoUnit.HOURS.between(t.getCreatedAt(), now));
            if (hoursOpen > slaHours) {
                result.add(new SlaBreachResponse(t.getId(), t.getSubject(), t.getPriority(), t.getStatus(),
                        t.getCreatedAt(), hoursOpen, slaHours));
            }
        }
        result.sort(Comparator.comparingLong((SlaBreachResponse b) -> b.hoursOpen() - b.slaHours())
                .reversed()
                .thenComparing(SlaBreachResponse::id));
        return result;
    }

    @Transactional(readOnly = true)
    public TicketStatsResponse stats() {
        List<Ticket> tickets = ticketRepository.findAll();
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String status : List.of("OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED")) {
            byStatus.put(status, 0L);
        }
        Map<String, Long> byPriority = new LinkedHashMap<>();
        for (String priority : List.of("LOW", "MEDIUM", "HIGH", "URGENT")) {
            byPriority.put(priority, 0L);
        }
        for (Ticket t : tickets) {
            if (byStatus.containsKey(t.getStatus())) {
                byStatus.merge(t.getStatus(), 1L, Long::sum);
            }
            if (byPriority.containsKey(t.getPriority())) {
                byPriority.merge(t.getPriority(), 1L, Long::sum);
            }
        }
        return new TicketStatsResponse(tickets.size(), byStatus, byPriority);
    }

    Ticket tim(Long id) {
        return ticketRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy yêu cầu hỗ trợ id=" + id));
    }
}
