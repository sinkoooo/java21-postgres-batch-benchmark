package dev.shivam.benchmark.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Intentionally models a typical naive JPA tree entity:
 * 1) GenerationType.IDENTITY disables Hibernate JDBC INSERT batching.
 * 2) Lazy @OneToMany children & attributes trigger severe N+1 queries during recursive serialization.
 */
@Entity
@Table(name = "resource_node")
public class ResourceNodeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "parent_id")
    private ResourceNodeEntity parent;

    @OneToMany(mappedBy = "parent", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    private List<ResourceNodeEntity> children = new ArrayList<>();

    @Column(name = "node_key", nullable = false, length = 128)
    private String nodeKey;

    @Column(name = "node_type", nullable = false, length = 32)
    private String nodeType;

    @Column(name = "tier_level", nullable = false)
    private int tierLevel;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @OneToMany(mappedBy = "node", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private List<NodeAttributeEntity> attributes = new ArrayList<>();

    public ResourceNodeEntity() {
    }

    public ResourceNodeEntity(String tenantId, ResourceNodeEntity parent, String nodeKey,
                              String nodeType, int tierLevel, String status) {
        this.tenantId = tenantId;
        this.parent = parent;
        this.nodeKey = nodeKey;
        this.nodeType = nodeType;
        this.tierLevel = tierLevel;
        this.status = status;
        this.createdAt = Instant.now();
    }

    public void addAttribute(String key, String value) {
        attributes.add(new NodeAttributeEntity(this, key, value));
    }

    public Long getId() {
        return id;
    }

    public String getTenantId() {
        return tenantId;
    }

    public ResourceNodeEntity getParent() {
        return parent;
    }

    public Long getParentId() {
        return parent != null ? parent.getId() : null;
    }

    public List<ResourceNodeEntity> getChildren() {
        return children;
    }

    public String getNodeKey() {
        return nodeKey;
    }

    public String getNodeType() {
        return nodeType;
    }

    public int getTierLevel() {
        return tierLevel;
    }

    public String getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<NodeAttributeEntity> getAttributes() {
        return attributes;
    }
}
