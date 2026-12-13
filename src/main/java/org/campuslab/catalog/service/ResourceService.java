package org.campuslab.catalog.service;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.Authentication;
import org.campuslab.catalog.dto.StockMovementDTO;
import java.util.List;

import org.campuslab.catalog.dto.BookingStockDTO;
import org.campuslab.catalog.dto.ResourceRequestDTO;
import org.campuslab.catalog.dto.ResourceResponseDTO;
import org.campuslab.catalog.dto.ResourceUpdateDTO;
import org.campuslab.catalog.dto.StockUpdateDTO;
import org.campuslab.catalog.entity.EquipmentDetail;
import org.campuslab.catalog.entity.Lab;
import org.campuslab.catalog.entity.MovementType;
import org.campuslab.catalog.entity.Resource;
import org.campuslab.catalog.entity.ResourceCategory;
import org.campuslab.catalog.entity.ResourceStatus;
import org.campuslab.catalog.entity.ResourceStock;
import org.campuslab.catalog.entity.ResourceStockMovement;
import org.campuslab.catalog.entity.ResourceType;
import org.campuslab.catalog.entity.SupplyDetail;
import org.campuslab.catalog.exception.ResourceNotFoundException;
import org.campuslab.catalog.mapper.ResourceMapper;
import org.campuslab.catalog.repository.EquipmentDetailRepository;
import org.campuslab.catalog.repository.LabRepository;
import org.campuslab.catalog.repository.ResourceCategoryRepository;
import org.campuslab.catalog.repository.ResourceRepository;
import org.campuslab.catalog.repository.ResourceStockMovementRepository;
import org.campuslab.catalog.repository.ResourceStockRepository;
import org.campuslab.catalog.repository.SupplyDetailRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

@Service
@Transactional
@RequiredArgsConstructor
public class ResourceService {

    private final ResourceRepository resourceRepository;
    private final ResourceCategoryRepository categoryRepository;
    private final LabRepository labRepository;
    private final EquipmentDetailRepository equipmentDetailRepository;
    private final SupplyDetailRepository supplyDetailRepository;
    private final ResourceStockRepository stockRepository;
    private final ResourceStockMovementRepository movementRepository;
    private final ResourceMapper mapper;

    @Transactional(readOnly = true)
    public List<ResourceResponseDTO> findAll(Long labId) {
        List<Resource> resources = labId != null
                ? resourceRepository.findByLabId(labId)
                : resourceRepository.findAll();
        return resources.stream().map(this::toDtoWithDetails).toList();
    }

    @Transactional(readOnly = true)
    public ResourceResponseDTO findById(Long id) {
        return toDtoWithDetails(getResource(id));
    }

    public ResourceResponseDTO create(ResourceRequestDTO dto) {
        Lab lab = labRepository.findById(dto.labId())
                .orElseThrow(() -> new ResourceNotFoundException("Laboratorio no encontrado: " + dto.labId()));
        ResourceCategory category = categoryRepository.findById(dto.categoryId())
                .orElseThrow(() -> new ResourceNotFoundException("Categoría no encontrada: " + dto.categoryId()));

        if (resourceRepository.existsByLabIdAndName(dto.labId(), dto.name())) {
            throw new IllegalStateException("Ya existe un recurso llamado '" + dto.name() + "' en ese laboratorio");
        }
        validatePerType(dto);

        Resource resource = Resource.builder()
                .lab(lab)
                .category(category)
                .name(dto.name())
                .resourceType(dto.resourceType())
                .status(dto.status())
                .build();
        resource = resourceRepository.save(resource);

        if (dto.resourceType() == ResourceType.EQUIPO) {
            equipmentDetailRepository.save(EquipmentDetail.builder()
                    .resource(resource)
                    .brand(dto.equipment().brand())
                    .model(dto.equipment().model())
                    .serialNumber(dto.equipment().serialNumber())
                    .build());
        }
        if (dto.resourceType() == ResourceType.INSUMO) {
            supplyDetailRepository.save(SupplyDetail.builder()
                    .resource(resource)
                    .unitOfMeasure(dto.unitOfMeasure())
                    .build());
        }
        if (dto.quantityTotal() != null) {
            stockRepository.save(ResourceStock.builder()
                    .resource(resource)
                    .quantityTotal(dto.quantityTotal())
                    .quantityAvailable(dto.quantityTotal())
                    .reorderThreshold(dto.reorderThreshold() != null ? dto.reorderThreshold() : 0)
                    .build());
        }
        return findById(resource.getId());
    }

    public ResourceResponseDTO update(Long id, ResourceUpdateDTO dto) {
        Resource resource = getResource(id);
        resource.setName(dto.name());
        resource.setStatus(dto.status());
        return toDtoWithDetails(resourceRepository.save(resource));
    }

    public ResourceResponseDTO adjustStock(Long id, StockUpdateDTO dto) {
        Resource resource = getResource(id);
        ResourceStock stock = stockRepository.findByResourceId(id)
                .orElseThrow(() -> new IllegalStateException("El recurso '" + resource.getName()
                        + "' no maneja stock (tipo " + resource.getResourceType() + ")"));

        boolean sinUnidades = stock.getQuantityTotal() == 0;
        int nuevoDisponible = stock.getQuantityAvailable() + dto.delta();
        if (nuevoDisponible < 0) {
            throw new IllegalStateException("Stock insuficiente: disponible="
                    + stock.getQuantityAvailable() + ", delta=" + dto.delta());
        }
        if (Boolean.TRUE.equals(dto.increaseTotal()) && dto.delta() > 0) {
            // Unidades nuevas: entran al inventario, así que suman al total además del disponible
            stock.setQuantityTotal(stock.getQuantityTotal() + dto.delta());
        }
        if (nuevoDisponible > stock.getQuantityTotal()) {
            throw new IllegalStateException("Excede la cantidad total (" + stock.getQuantityTotal()
                    + "): resultado=" + nuevoDisponible);
        }
        if (Boolean.TRUE.equals(dto.decreaseTotal()) && dto.delta() < 0) {
            // Baja definitiva: solo se pueden dar de baja unidades disponibles, así que las prestadas no se tocan
            stock.setQuantityTotal(stock.getQuantityTotal() + dto.delta());
        }
        stock.setQuantityAvailable(nuevoDisponible);
        stockRepository.save(stock);
        syncStatusWithStock(resource, stock);
        // Un equipo sin ninguna unidad queda de baja; si después se compran más, vuelve a estar disponible
        if (resource.getResourceType() == ResourceType.EQUIPO) {
            if (stock.getQuantityTotal() == 0) {
                resource.setStatus(ResourceStatus.BAJA);
            } else if (sinUnidades && resource.getStatus() == ResourceStatus.BAJA) {
                resource.setStatus(ResourceStatus.DISPONIBLE);
            }
        }
        movementRepository.save(toMovement(resource, dto));
        return toDtoWithDetails(resource);
    }

    /**
     * Toma 1 unidad del recurso para una reserva que acaba de aprobarse.
     *
     * Solo los EQUIPOS descuentan stock por reserva (las salas no tienen unidades y los insumos se
     * consumen, no se prestan). Es idempotente por reserva: si esa reserva ya tiene la unidad tomada,
     * no vuelve a descontar. Sin unidades disponibles lanza IllegalStateException (409).
     */
    public BookingStockDTO holdStockForBooking(Long resourceId, Long bookingId) {
        Resource resource = getResource(resourceId);
        ResourceStock stock = lockStockIfBookable(resource);
        if (stock == null) {
            return BookingStockDTO.unmanaged(resourceId, bookingId);
        }
        if (unitsHeldByBooking(resourceId, bookingId) > 0) {
            return new BookingStockDTO(resourceId, bookingId, true, false, stock.getQuantityAvailable());
        }
        if (stock.getQuantityAvailable() < 1) {
            throw new IllegalStateException("No hay stock disponible de '" + resource.getName()
                    + "' (0 de " + stock.getQuantityTotal() + ")");
        }
        stock.setQuantityAvailable(stock.getQuantityAvailable() - 1);
        stockRepository.save(stock);
        syncStatusWithStock(resource, stock);
        movementRepository.save(bookingMovement(resource, MovementType.RESERVA, -1, bookingId,
                "Reserva #" + bookingId + " aprobada"));
        return new BookingStockDTO(resourceId, bookingId, true, true, stock.getQuantityAvailable());
    }

    /**
     * Devuelve la unidad que una reserva tenía tomada (devuelta o cancelada después de aprobarse).
     * Idempotente: si la reserva no tiene nada tomado, no cambia el stock.
     */
    public BookingStockDTO releaseStockForBooking(Long resourceId, Long bookingId) {
        Resource resource = getResource(resourceId);
        ResourceStock stock = lockStockIfBookable(resource);
        if (stock == null) {
            return BookingStockDTO.unmanaged(resourceId, bookingId);
        }
        if (unitsHeldByBooking(resourceId, bookingId) <= 0) {
            return new BookingStockDTO(resourceId, bookingId, true, false, stock.getQuantityAvailable());
        }
        stock.setQuantityAvailable(Math.min(stock.getQuantityTotal(), stock.getQuantityAvailable() + 1));
        stockRepository.save(stock);
        syncStatusWithStock(resource, stock);
        movementRepository.save(bookingMovement(resource, MovementType.DEVOLUCION, 1, bookingId,
                "Reserva #" + bookingId + " liberada"));
        return new BookingStockDTO(resourceId, bookingId, true, true, stock.getQuantityAvailable());
    }

    public void delete(Long id) {
        resourceRepository.delete(getResource(id));
    }

    /**
     * Un equipo sin unidades disponibles pasa a EN_USO y vuelve a DISPONIBLE cuando recupera alguna.
     * MANTENIMIENTO y BAJA son decisiones manuales: nunca se tocan.
     */
    private void syncStatusWithStock(Resource resource, ResourceStock stock) {
        if (resource.getResourceType() != ResourceType.EQUIPO) {
            return;
        }
        if (stock.getQuantityAvailable() == 0 && resource.getStatus() == ResourceStatus.DISPONIBLE) {
            resource.setStatus(ResourceStatus.EN_USO);
        } else if (stock.getQuantityAvailable() > 0 && resource.getStatus() == ResourceStatus.EN_USO) {
            resource.setStatus(ResourceStatus.DISPONIBLE);
        }
    }

    /** Stock del recurso (con la fila bloqueada) si es un equipo; null si no descuenta por reserva. */
    private ResourceStock lockStockIfBookable(Resource resource) {
        if (resource.getResourceType() != ResourceType.EQUIPO) {
            return null;
        }
        return stockRepository.findByResourceIdForUpdate(resource.getId()).orElse(null);
    }

    /** Unidades que la reserva tiene tomadas hoy: lo reservado menos lo devuelto. */
    private long unitsHeldByBooking(Long resourceId, Long bookingId) {
        return -movementRepository.netQuantityForBooking(resourceId, bookingId,
                List.of(MovementType.RESERVA, MovementType.DEVOLUCION));
    }

    private ResourceStockMovement bookingMovement(Resource resource, MovementType type, int quantity,
                                                  Long bookingId, String note) {
        return ResourceStockMovement.builder()
                .resource(resource)
                .movementType(type)
                .quantity(quantity)
                .referenceBookingId(bookingId)
                .note(note)
                .performedBy(currentUser())
                .build();
    }

    private void validatePerType(ResourceRequestDTO dto) {
        if (dto.resourceType() == ResourceType.EQUIPO) {
            if (dto.equipment() == null || isBlank(dto.equipment().serialNumber())) {
                throw new IllegalStateException("Los EQUIPOS requieren 'equipment' con número de serie");
            }
            if (equipmentDetailRepository.existsBySerialNumber(dto.equipment().serialNumber())) {
                throw new IllegalStateException("Número de serie ya registrado: " + dto.equipment().serialNumber());
            }
            if (dto.quantityTotal() == null) {
                throw new IllegalStateException("Los EQUIPOS requieren 'quantityTotal'");
            }
        }
        if (dto.resourceType() == ResourceType.INSUMO) {
            if (isBlank(dto.unitOfMeasure())) {
                throw new IllegalStateException("Los INSUMOS requieren 'unitOfMeasure'");
            }
            if (dto.quantityTotal() == null) {
                throw new IllegalStateException("Los INSUMOS requieren 'quantityTotal'");
            }
        }
    }

    /** Historial de stock de un recurso, del más reciente al más antiguo (hasta 100). */
    public List<StockMovementDTO> findMovements(Long resourceId) {
        getResource(resourceId);
        return movementRepository.findTop100ByResourceIdOrderByOccurredAtDesc(resourceId).stream()
                .map(m -> new StockMovementDTO(m.getId(), m.getMovementType(), m.getQuantity(),
                        m.getReferenceBookingId(), m.getOccurredAt(), m.getNote(), m.getPerformedBy()))
                .toList();
    }

    /** Nombre (o correo) de quien hace la petición; null si no viene de un usuario. */
    private static String currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) return null;
        String name = jwt.getClaimAsString("name");
        if (name != null && !name.isBlank()) return name;
        return jwt.hasClaim("email") ? jwt.getClaimAsString("email") : jwt.getClaimAsString("preferred_username");
    }

    private ResourceStockMovement toMovement(Resource resource, StockUpdateDTO dto) {

        MovementType type;
        if (dto.referenceBookingId() != null) {
            type = dto.delta() < 0 ? MovementType.RESERVA : MovementType.DEVOLUCION;
        } else {
            type = dto.delta() < 0 ? MovementType.SALIDA : MovementType.ENTRADA;
        }
        return ResourceStockMovement.builder()
                .resource(resource)
                .movementType(type)
                .quantity(dto.delta())
                .referenceBookingId(dto.referenceBookingId())
                .note(dto.note())
                .performedBy(currentUser())
                .build();
    }

    private ResourceResponseDTO toDtoWithDetails(Resource resource) {
        return mapper.toDto(
                resource,
                stockRepository.findByResourceId(resource.getId()).orElse(null),
                equipmentDetailRepository.findById(resource.getId()).orElse(null),
                supplyDetailRepository.findById(resource.getId()).orElse(null));
    }

    private Resource getResource(Long id) {
        return resourceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Recurso no encontrado: " + id));
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
