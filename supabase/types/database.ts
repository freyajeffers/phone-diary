export type Json =
  | string
  | number
  | boolean
  | null
  | { [key: string]: Json | undefined }
  | Json[]

export type Database = {
  // Allows to automatically instantiate createClient with right options
  // instead of createClient<Database, { PostgrestVersion: 'XX' }>(URL, KEY)
  __InternalSupabase: {
    PostgrestVersion: "14.18"
  }
  graphql_public: {
    Tables: {
      [_ in never]: never
    }
    Views: {
      [_ in never]: never
    }
    Functions: {
      graphql: {
        Args: {
          extensions?: Json
          operationName?: string
          query?: string
          variables?: Json
        }
        Returns: Json
      }
    }
    Enums: {
      [_ in never]: never
    }
    CompositeTypes: {
      [_ in never]: never
    }
  }
  public: {
    Tables: {
      alerts: {
        Row: {
          acknowledged_at: string | null
          acknowledged_by: string | null
          created_at: string
          dedupe_key: string
          device_id: string | null
          evidence: Json
          evidence_refs: Json
          family_id: string
          id: string
          kind: string
          resolved_at: string | null
          severity: string
          state: string
        }
        Insert: {
          acknowledged_at?: string | null
          acknowledged_by?: string | null
          created_at?: string
          dedupe_key: string
          device_id?: string | null
          evidence?: Json
          evidence_refs?: Json
          family_id: string
          id?: string
          kind: string
          resolved_at?: string | null
          severity: string
          state?: string
        }
        Update: {
          acknowledged_at?: string | null
          acknowledged_by?: string | null
          created_at?: string
          dedupe_key?: string
          device_id?: string | null
          evidence?: Json
          evidence_refs?: Json
          family_id?: string
          id?: string
          kind?: string
          resolved_at?: string | null
          severity?: string
          state?: string
        }
        Relationships: [
          {
            foreignKeyName: "alerts_acknowledged_by_fkey"
            columns: ["acknowledged_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "alerts_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "alerts_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      app_capture_blocks: {
        Row: {
          blocked_by: string | null
          created_at: string
          device_id: string
          package_name: string
        }
        Insert: {
          blocked_by?: string | null
          created_at?: string
          device_id: string
          package_name: string
        }
        Update: {
          blocked_by?: string | null
          created_at?: string
          device_id?: string
          package_name?: string
        }
        Relationships: [
          {
            foreignKeyName: "app_capture_blocks_blocked_by_fkey"
            columns: ["blocked_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "app_capture_blocks_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
        ]
      }
      archived_device_events: {
        Row: {
          archived_at: string
          consent_category: string | null
          consent_version: number | null
          device_id: string
          embedding: string | null
          entry_hash: string
          event_id: string
          event_type: string
          family_id: string
          id: string
          observed_at: string
          payload: Json
          policy_revision: number | null
          prev_hash: string
          received_at: string
          recorded_at: string
          retention_expires_at: string
          schema_version: number
          search_text: string | null
          search_vector: unknown
          source: string
          status: string
          timezone: string | null
        }
        Insert: {
          archived_at?: string
          consent_category?: string | null
          consent_version?: number | null
          device_id: string
          embedding?: string | null
          entry_hash: string
          event_id: string
          event_type: string
          family_id: string
          id?: string
          observed_at: string
          payload?: Json
          policy_revision?: number | null
          prev_hash: string
          received_at?: string
          recorded_at: string
          retention_expires_at: string
          schema_version?: number
          search_text?: string | null
          search_vector?: unknown
          source?: string
          status?: string
          timezone?: string | null
        }
        Update: {
          archived_at?: string
          consent_category?: string | null
          consent_version?: number | null
          device_id?: string
          embedding?: string | null
          entry_hash?: string
          event_id?: string
          event_type?: string
          family_id?: string
          id?: string
          observed_at?: string
          payload?: Json
          policy_revision?: number | null
          prev_hash?: string
          received_at?: string
          recorded_at?: string
          retention_expires_at?: string
          schema_version?: number
          search_text?: string | null
          search_vector?: unknown
          source?: string
          status?: string
          timezone?: string | null
        }
        Relationships: []
      }
      audit_log: {
        Row: {
          action: string
          actor_id: string | null
          actor_type: string
          created_at: string
          detail: Json
          entry_hash: string
          family_id: string
          id: string
          ip_hash: string | null
          prev_hash: string
          request_id: string | null
          target_id: string | null
          target_type: string | null
        }
        Insert: {
          action: string
          actor_id?: string | null
          actor_type: string
          created_at?: string
          detail?: Json
          entry_hash: string
          family_id: string
          id?: string
          ip_hash?: string | null
          prev_hash: string
          request_id?: string | null
          target_id?: string | null
          target_type?: string | null
        }
        Update: {
          action?: string
          actor_id?: string | null
          actor_type?: string
          created_at?: string
          detail?: Json
          entry_hash?: string
          family_id?: string
          id?: string
          ip_hash?: string | null
          prev_hash?: string
          request_id?: string | null
          target_id?: string | null
          target_type?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "audit_log_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      backup_keys: {
        Row: {
          created_at: string
          device_id: string
          key_material: string
          rotated_at: string | null
        }
        Insert: {
          created_at?: string
          device_id: string
          key_material: string
          rotated_at?: string | null
        }
        Update: {
          created_at?: string
          device_id?: string
          key_material?: string
          rotated_at?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "backup_keys_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: true
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
        ]
      }
      backups: {
        Row: {
          created_at: string
          device_id: string
          id: string
          sha256: string
          size_bytes: number
        }
        Insert: {
          created_at?: string
          device_id: string
          id?: string
          sha256: string
          size_bytes?: number
        }
        Update: {
          created_at?: string
          device_id?: string
          id?: string
          sha256?: string
          size_bytes?: number
        }
        Relationships: [
          {
            foreignKeyName: "backups_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
        ]
      }
      commands: {
        Row: {
          applied_at: string | null
          device_id: string
          expires_at: string
          family_id: string
          id: string
          issued_at: string
          issued_by: string | null
          kind: string
          nonce: string
          payload: Json
          rejection_code: string | null
          state: string
        }
        Insert: {
          applied_at?: string | null
          device_id: string
          expires_at: string
          family_id: string
          id?: string
          issued_at?: string
          issued_by?: string | null
          kind: string
          nonce?: string
          payload?: Json
          rejection_code?: string | null
          state?: string
        }
        Update: {
          applied_at?: string | null
          device_id?: string
          expires_at?: string
          family_id?: string
          id?: string
          issued_at?: string
          issued_by?: string | null
          kind?: string
          nonce?: string
          payload?: Json
          rejection_code?: string | null
          state?: string
        }
        Relationships: [
          {
            foreignKeyName: "commands_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "commands_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "commands_issued_by_fkey"
            columns: ["issued_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      comms_metadata: {
        Row: {
          device_id: string
          direction: string
          duration_seconds: number | null
          expires_at: string
          family_id: string
          id: string
          kind: string
          meta: Json
          occurred_at: string
          package_name: string | null
          peer_hash: string
          peer_hash_key: string
          received_at: string
        }
        Insert: {
          device_id: string
          direction?: string
          duration_seconds?: number | null
          expires_at?: string
          family_id: string
          id?: string
          kind: string
          meta?: Json
          occurred_at: string
          package_name?: string | null
          peer_hash: string
          peer_hash_key?: string
          received_at?: string
        }
        Update: {
          device_id?: string
          direction?: string
          duration_seconds?: number | null
          expires_at?: string
          family_id?: string
          id?: string
          kind?: string
          meta?: Json
          occurred_at?: string
          package_name?: string | null
          peer_hash?: string
          peer_hash_key?: string
          received_at?: string
        }
        Relationships: [
          {
            foreignKeyName: "comms_metadata_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "comms_metadata_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      context_snapshots: {
        Row: {
          captured_at: string
          device_id: string
          expires_at: string
          family_id: string
          fields: Json
          id: string
          local_date: string
        }
        Insert: {
          captured_at?: string
          device_id: string
          expires_at?: string
          family_id: string
          fields: Json
          id?: string
          local_date: string
        }
        Update: {
          captured_at?: string
          device_id?: string
          expires_at?: string
          family_id?: string
          fields?: Json
          id?: string
          local_date?: string
        }
        Relationships: [
          {
            foreignKeyName: "context_snapshots_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "context_snapshots_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      daily_summaries: {
        Row: {
          aggregation_version: number
          bucket_rows: number
          completeness: string
          computed_at: string
          device_id: string
          family_id: string
          id: string
          local_date: string
          timezone: string
          top_apps: Json
          total_foreground_seconds: number
        }
        Insert: {
          aggregation_version?: number
          bucket_rows?: number
          completeness: string
          computed_at?: string
          device_id: string
          family_id: string
          id?: string
          local_date: string
          timezone: string
          top_apps?: Json
          total_foreground_seconds: number
        }
        Update: {
          aggregation_version?: number
          bucket_rows?: number
          completeness?: string
          computed_at?: string
          device_id?: string
          family_id?: string
          id?: string
          local_date?: string
          timezone?: string
          top_apps?: Json
          total_foreground_seconds?: number
        }
        Relationships: [
          {
            foreignKeyName: "daily_summaries_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "daily_summaries_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      device_apps: {
        Row: {
          device_id: string
          first_seen_at: string
          is_system: boolean
          label: string | null
          last_seen_at: string
          package_name: string
          removed_at: string | null
          version_name: string | null
        }
        Insert: {
          device_id: string
          first_seen_at?: string
          is_system?: boolean
          label?: string | null
          last_seen_at?: string
          package_name: string
          removed_at?: string | null
          version_name?: string | null
        }
        Update: {
          device_id?: string
          first_seen_at?: string
          is_system?: boolean
          label?: string | null
          last_seen_at?: string
          package_name?: string
          removed_at?: string | null
          version_name?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "device_apps_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
        ]
      }
      device_capabilities: {
        Row: {
          capability: string
          checked_at: string
          device_id: string
          state: string
        }
        Insert: {
          capability: string
          checked_at?: string
          device_id: string
          state: string
        }
        Update: {
          capability?: string
          checked_at?: string
          device_id?: string
          state?: string
        }
        Relationships: [
          {
            foreignKeyName: "device_capabilities_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
        ]
      }
      device_attestations: {
        Row: {
          app_version: string | null
          device_id: string
          family_id: string
          id: string
          kind: string
          observed_at: string
          security_level: string | null
          verdict: Json
        }
        Insert: {
          app_version?: string | null
          device_id: string
          family_id: string
          id?: string
          kind: string
          observed_at?: string
          security_level?: string | null
          verdict?: Json
        }
        Update: {
          app_version?: string | null
          device_id?: string
          family_id?: string
          id?: string
          kind?: string
          observed_at?: string
          security_level?: string | null
          verdict?: Json
        }
        Relationships: [
          {
            foreignKeyName: "device_attestations_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "device_attestations_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      device_events: {
        Row: {
          consent_category: string | null
          consent_version: number | null
          device_id: string
          entry_hash: string
          event_id: string
          event_type: string
          family_id: string
          id: string
          observed_at: string
          payload: Json
          policy_revision: number | null
          prev_hash: string
          received_at: string
          recorded_at: string
          retention_expires_at: string
          schema_version: number
          search_text: string | null
          search_vector: unknown
          source: string
          status: string
          timezone: string | null
        }
        Insert: {
          consent_category?: string | null
          consent_version?: number | null
          device_id: string
          entry_hash: string
          event_id: string
          event_type: string
          family_id: string
          id?: string
          observed_at: string
          payload?: Json
          policy_revision?: number | null
          prev_hash: string
          received_at?: string
          recorded_at: string
          retention_expires_at: string
          schema_version?: number
          search_text?: string | null
          search_vector?: unknown
          source?: string
          status?: string
          timezone?: string | null
        }
        Update: {
          consent_category?: string | null
          consent_version?: number | null
          device_id?: string
          entry_hash?: string
          event_id?: string
          event_type?: string
          family_id?: string
          id?: string
          observed_at?: string
          payload?: Json
          policy_revision?: number | null
          prev_hash?: string
          received_at?: string
          recorded_at?: string
          retention_expires_at?: string
          schema_version?: number
          search_text?: string | null
          search_vector?: unknown
          source?: string
          status?: string
          timezone?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "device_events_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "device_events_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      devices: {
        Row: {
          app_version: string | null
          attestation_level: string | null
          created_at: string
          enrollment_state: string
          family_id: string
          id: string
          info: Json
          key_fingerprint: string
          last_policy_revision: number | null
          last_seen_at: string | null
          last_sync_seq: number
          model: string | null
          nickname: string
          os_version: string | null
          platform: string
          policy_state: string
          public_key_pem: string
          revoked_at: string | null
          revoked_by: string | null
          timezone: string | null
          user_id: string | null
        }
        Insert: {
          app_version?: string | null
          attestation_level?: string | null
          created_at?: string
          enrollment_state?: string
          family_id: string
          id?: string
          info?: Json
          key_fingerprint: string
          last_policy_revision?: number | null
          last_seen_at?: string | null
          last_sync_seq?: number
          model?: string | null
          nickname: string
          os_version?: string | null
          platform?: string
          policy_state?: string
          public_key_pem: string
          revoked_at?: string | null
          revoked_by?: string | null
          timezone?: string | null
          user_id?: string | null
        }
        Update: {
          app_version?: string | null
          attestation_level?: string | null
          created_at?: string
          enrollment_state?: string
          family_id?: string
          id?: string
          info?: Json
          key_fingerprint?: string
          last_policy_revision?: number | null
          last_seen_at?: string | null
          last_sync_seq?: number
          model?: string | null
          nickname?: string
          os_version?: string | null
          platform?: string
          policy_state?: string
          public_key_pem?: string
          revoked_at?: string | null
          revoked_by?: string | null
          timezone?: string | null
          user_id?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "devices_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "devices_revoked_by_fkey"
            columns: ["revoked_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "devices_user_id_fkey"
            columns: ["user_id"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      enrollment_sessions: {
        Row: {
          attempts: number
          code_hash: string
          consumed_at: string | null
          created_at: string
          created_by: string
          device_id: string | null
          expires_at: string
          family_id: string
          id: string
        }
        Insert: {
          attempts?: number
          code_hash: string
          consumed_at?: string | null
          created_at?: string
          created_by: string
          device_id?: string | null
          expires_at: string
          family_id: string
          id?: string
        }
        Update: {
          attempts?: number
          code_hash?: string
          consumed_at?: string | null
          created_at?: string
          created_by?: string
          device_id?: string | null
          expires_at?: string
          family_id?: string
          id?: string
        }
        Relationships: [
          {
            foreignKeyName: "enrollment_sessions_created_by_fkey"
            columns: ["created_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "enrollment_sessions_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "enrollment_sessions_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      event_embeddings: {
        Row: {
          created_at: string
          embedding: string
          event_row_id: string
          model: string
        }
        Insert: {
          created_at?: string
          embedding: string
          event_row_id: string
          model?: string
        }
        Update: {
          created_at?: string
          embedding?: string
          event_row_id?: string
          model?: string
        }
        Relationships: [
          {
            foreignKeyName: "event_embeddings_event_row_id_fkey"
            columns: ["event_row_id"]
            isOneToOne: true
            referencedRelation: "device_events"
            referencedColumns: ["id"]
          },
        ]
      }
      families: {
        Row: {
          created_at: string
          created_by: string
          data_region: string
          deletion_state: string
          id: string
          name: string
          plan: string
          timezone: string
        }
        Insert: {
          created_at?: string
          created_by: string
          data_region?: string
          deletion_state?: string
          id?: string
          name: string
          plan?: string
          timezone?: string
        }
        Update: {
          created_at?: string
          created_by?: string
          data_region?: string
          deletion_state?: string
          id?: string
          name?: string
          plan?: string
          timezone?: string
        }
        Relationships: [
          {
            foreignKeyName: "families_created_by_fkey"
            columns: ["created_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      family_chain: {
        Row: {
          family_id: string
          head_hash: string
          seq: number
          updated_at: string
        }
        Insert: {
          family_id: string
          head_hash: string
          seq?: number
          updated_at?: string
        }
        Update: {
          family_id?: string
          head_hash?: string
          seq?: number
          updated_at?: string
        }
        Relationships: [
          {
            foreignKeyName: "family_chain_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: true
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      family_invites: {
        Row: {
          accepted_at: string | null
          created_at: string
          created_by: string
          email: string | null
          expires_at: string
          family_id: string
          id: string
          revoked_at: string | null
          role: string
          token_hash: string
        }
        Insert: {
          accepted_at?: string | null
          created_at?: string
          created_by: string
          email?: string | null
          expires_at: string
          family_id: string
          id?: string
          revoked_at?: string | null
          role: string
          token_hash: string
        }
        Update: {
          accepted_at?: string | null
          created_at?: string
          created_by?: string
          email?: string | null
          expires_at?: string
          family_id?: string
          id?: string
          revoked_at?: string | null
          role?: string
          token_hash?: string
        }
        Relationships: [
          {
            foreignKeyName: "family_invites_created_by_fkey"
            columns: ["created_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "family_invites_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      family_memberships: {
        Row: {
          accepted_at: string | null
          created_at: string
          family_id: string
          id: string
          invited_by: string | null
          role: string
          status: string
          user_id: string
        }
        Insert: {
          accepted_at?: string | null
          created_at?: string
          family_id: string
          id?: string
          invited_by?: string | null
          role: string
          status?: string
          user_id: string
        }
        Update: {
          accepted_at?: string | null
          created_at?: string
          family_id?: string
          id?: string
          invited_by?: string | null
          role?: string
          status?: string
          user_id?: string
        }
        Relationships: [
          {
            foreignKeyName: "family_memberships_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "family_memberships_invited_by_fkey"
            columns: ["invited_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "family_memberships_user_id_fkey"
            columns: ["user_id"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      job_runs: {
        Row: {
          cadence: string
          failures: number
          job: string
          last_error: string | null
          last_failure_at: string | null
          last_result: Json
          last_started_at: string | null
          last_success_at: string | null
          runs: number
          since: string
        }
        Insert: {
          cadence?: string
          failures?: number
          job: string
          last_error?: string | null
          last_failure_at?: string | null
          last_result?: Json
          last_started_at?: string | null
          last_success_at?: string | null
          runs?: number
          since?: string
        }
        Update: {
          cadence?: string
          failures?: number
          job?: string
          last_error?: string | null
          last_failure_at?: string | null
          last_result?: Json
          last_started_at?: string | null
          last_success_at?: string | null
          runs?: number
          since?: string
        }
        Relationships: []
      }
      ops_alerts: {
        Row: {
          created_at: string
          dedupe_key: string
          evidence: Json
          id: string
          kind: string
          last_seen_at: string
          resolved_at: string | null
          severity: string
          state: string
        }
        Insert: {
          created_at?: string
          dedupe_key: string
          evidence?: Json
          id?: string
          kind: string
          last_seen_at?: string
          resolved_at?: string | null
          severity: string
          state?: string
        }
        Update: {
          created_at?: string
          dedupe_key?: string
          evidence?: Json
          id?: string
          kind?: string
          last_seen_at?: string
          resolved_at?: string | null
          severity?: string
          state?: string
        }
        Relationships: []
      }
      permission_consents: {
        Row: {
          category: string
          created_at: string
          device_id: string
          disclosure_version: number
          enabled: boolean
          family_id: string
          granted_at: string | null
          id: string
          native_state: string | null
          revoked_at: string | null
          source: string
        }
        Insert: {
          category: string
          created_at?: string
          device_id: string
          disclosure_version: number
          enabled: boolean
          family_id: string
          granted_at?: string | null
          id?: string
          native_state?: string | null
          revoked_at?: string | null
          source: string
        }
        Update: {
          category?: string
          created_at?: string
          device_id?: string
          disclosure_version?: number
          enabled?: boolean
          family_id?: string
          granted_at?: string | null
          id?: string
          native_state?: string | null
          revoked_at?: string | null
          source?: string
        }
        Relationships: [
          {
            foreignKeyName: "permission_consents_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "permission_consents_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      policies: {
        Row: {
          created_at: string
          created_by: string
          current_revision: number
          device_id: string
          family_id: string
          id: string
          status: string
          updated_at: string
        }
        Insert: {
          created_at?: string
          created_by: string
          current_revision?: number
          device_id: string
          family_id: string
          id?: string
          status?: string
          updated_at?: string
        }
        Update: {
          created_at?: string
          created_by?: string
          current_revision?: number
          device_id?: string
          family_id?: string
          id?: string
          status?: string
          updated_at?: string
        }
        Relationships: [
          {
            foreignKeyName: "policies_created_by_fkey"
            columns: ["created_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "policies_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: true
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "policies_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      policy_acknowledgements: {
        Row: {
          acknowledged_at: string
          device_id: string
          family_id: string
          id: string
          reason_code: string | null
          result: string
          revision: number
        }
        Insert: {
          acknowledged_at?: string
          device_id: string
          family_id: string
          id?: string
          reason_code?: string | null
          result: string
          revision: number
        }
        Update: {
          acknowledged_at?: string
          device_id?: string
          family_id?: string
          id?: string
          reason_code?: string | null
          result?: string
          revision?: number
        }
        Relationships: [
          {
            foreignKeyName: "policy_acknowledgements_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "policy_acknowledgements_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      policy_revisions: {
        Row: {
          body: Json
          body_sha256: string
          device_id: string
          effective_from: string
          envelope: Json
          expires_at: string | null
          family_id: string
          id: string
          policy_id: string
          published_at: string
          published_by: string
          revision: number
          signature: string
          signing_key_id: string
          superseded_at: string | null
        }
        Insert: {
          body: Json
          body_sha256: string
          device_id: string
          effective_from?: string
          envelope: Json
          expires_at?: string | null
          family_id: string
          id?: string
          policy_id: string
          published_at?: string
          published_by: string
          revision: number
          signature: string
          signing_key_id: string
          superseded_at?: string | null
        }
        Update: {
          body?: Json
          body_sha256?: string
          device_id?: string
          effective_from?: string
          envelope?: Json
          expires_at?: string | null
          family_id?: string
          id?: string
          policy_id?: string
          published_at?: string
          published_by?: string
          revision?: number
          signature?: string
          signing_key_id?: string
          superseded_at?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "policy_revisions_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "policy_revisions_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "policy_revisions_policy_id_fkey"
            columns: ["policy_id"]
            isOneToOne: false
            referencedRelation: "policies"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "policy_revisions_published_by_fkey"
            columns: ["published_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      push_endpoints: {
        Row: {
          auth: string | null
          auth_secret: string | null
          created_at: string
          device_id: string
          distributor: string
          endpoint: string
          failure_count: number
          family_id: string
          last_failure_at: string | null
          last_success_at: string | null
          p256dh: string | null
          status: string
          updated_at: string
        }
        Insert: {
          auth?: string | null
          auth_secret?: string | null
          created_at?: string
          device_id: string
          distributor: string
          endpoint: string
          failure_count?: number
          family_id: string
          last_failure_at?: string | null
          last_success_at?: string | null
          p256dh?: string | null
          status?: string
          updated_at?: string
        }
        Update: {
          auth?: string | null
          auth_secret?: string | null
          created_at?: string
          device_id?: string
          distributor?: string
          endpoint?: string
          failure_count?: number
          family_id?: string
          last_failure_at?: string | null
          last_success_at?: string | null
          p256dh?: string | null
          status?: string
          updated_at?: string
        }
        Relationships: [
          {
            foreignKeyName: "push_endpoints_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: true
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "push_endpoints_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      restore_authorizations: {
        Row: {
          code_hash: string
          consumed_at: string | null
          consumed_by: string | null
          created_at: string
          created_by: string
          device_id: string
          expires_at: string
          family_id: string
          id: string
        }
        Insert: {
          code_hash: string
          consumed_at?: string | null
          consumed_by?: string | null
          created_at?: string
          created_by: string
          device_id: string
          expires_at: string
          family_id: string
          id?: string
        }
        Update: {
          code_hash?: string
          consumed_at?: string | null
          consumed_by?: string | null
          created_at?: string
          created_by?: string
          device_id?: string
          expires_at?: string
          family_id?: string
          id?: string
        }
        Relationships: [
          {
            foreignKeyName: "restore_authorizations_created_by_fkey"
            columns: ["created_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "restore_authorizations_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "restore_authorizations_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      retention_settings: {
        Row: {
          default_days: number
          device_id: string
          updated_at: string
          updated_by: string | null
        }
        Insert: {
          default_days?: number
          device_id: string
          updated_at?: string
          updated_by?: string | null
        }
        Update: {
          default_days?: number
          device_id?: string
          updated_at?: string
          updated_by?: string | null
        }
        Relationships: [
          {
            foreignKeyName: "retention_settings_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: true
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "retention_settings_updated_by_fkey"
            columns: ["updated_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      signing_keys: {
        Row: {
          algorithm: string
          created_at: string
          key_id: string
          public_key_pem: string
          retired_at: string | null
          status: string
        }
        Insert: {
          algorithm?: string
          created_at?: string
          key_id: string
          public_key_pem: string
          retired_at?: string | null
          status?: string
        }
        Update: {
          algorithm?: string
          created_at?: string
          key_id?: string
          public_key_pem?: string
          retired_at?: string | null
          status?: string
        }
        Relationships: []
      }
      time_requests: {
        Row: {
          created_at: string
          device_id: string
          family_id: string
          granted_command_id: string | null
          id: string
          minutes_requested: number
          note: string | null
          package_name: string
          resolved_at: string | null
          resolved_by: string | null
          state: string
        }
        Insert: {
          created_at?: string
          device_id: string
          family_id: string
          granted_command_id?: string | null
          id?: string
          minutes_requested: number
          note?: string | null
          package_name: string
          resolved_at?: string | null
          resolved_by?: string | null
          state?: string
        }
        Update: {
          created_at?: string
          device_id?: string
          family_id?: string
          granted_command_id?: string | null
          id?: string
          minutes_requested?: number
          note?: string | null
          package_name?: string
          resolved_at?: string | null
          resolved_by?: string | null
          state?: string
        }
        Relationships: [
          {
            foreignKeyName: "time_requests_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "time_requests_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "time_requests_granted_command_id_fkey"
            columns: ["granted_command_id"]
            isOneToOne: false
            referencedRelation: "commands"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "time_requests_resolved_by_fkey"
            columns: ["resolved_by"]
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
          },
        ]
      }
      usage_buckets: {
        Row: {
          category: string | null
          completeness: string
          device_id: string
          family_id: string
          foreground_seconds: number
          id: string
          last_sync_at: string
          local_date: string
          package_name: string
          source: string
          timezone: string
        }
        Insert: {
          category?: string | null
          completeness?: string
          device_id: string
          family_id: string
          foreground_seconds: number
          id?: string
          last_sync_at?: string
          local_date: string
          package_name: string
          source?: string
          timezone?: string
        }
        Update: {
          category?: string | null
          completeness?: string
          device_id?: string
          family_id?: string
          foreground_seconds?: number
          id?: string
          last_sync_at?: string
          local_date?: string
          package_name?: string
          source?: string
          timezone?: string
        }
        Relationships: [
          {
            foreignKeyName: "usage_buckets_device_id_fkey"
            columns: ["device_id"]
            isOneToOne: false
            referencedRelation: "devices"
            referencedColumns: ["id"]
          },
          {
            foreignKeyName: "usage_buckets_family_id_fkey"
            columns: ["family_id"]
            isOneToOne: false
            referencedRelation: "families"
            referencedColumns: ["id"]
          },
        ]
      }
      users: {
        Row: {
          created_at: string
          disabled_at: string | null
          display_name: string
          id: string
          locale: string
          timezone: string
        }
        Insert: {
          created_at?: string
          disabled_at?: string | null
          display_name?: string
          id: string
          locale?: string
          timezone?: string
        }
        Update: {
          created_at?: string
          disabled_at?: string | null
          display_name?: string
          id?: string
          locale?: string
          timezone?: string
        }
        Relationships: []
      }
    }
    Views: {
      all_device_events: {
        Row: {
          archived: boolean | null
          consent_category: string | null
          consent_version: number | null
          device_id: string | null
          embedding: string | null
          entry_hash: string | null
          event_id: string | null
          event_type: string | null
          family_id: string | null
          id: string | null
          observed_at: string | null
          payload: Json | null
          policy_revision: number | null
          prev_hash: string | null
          received_at: string | null
          recorded_at: string | null
          retention_expires_at: string | null
          schema_version: number | null
          search_text: string | null
          search_vector: unknown
          source: string | null
          status: string | null
          timezone: string | null
        }
        Relationships: []
      }
    }
    Functions: {
      append_audit: {
        Args: {
          p_action: string
          p_actor: string
          p_actor_type: string
          p_detail?: Json
          p_family: string
          p_target?: string
          p_target_type?: string
        }
        Returns: string
      }
      current_device_id: { Args: never; Returns: string }
      device_collection_gaps: { Args: { p_device: string }; Returns: Json }
      embedding_storage_health_v1: {
        Args: {
          p_dead_tuples?: number
          p_last_autovacuum?: string
          p_live_bytes?: number
          p_live_tuples?: number
        }
        Returns: Json
      }
      ensure_user: { Args: { p_display_name?: string }; Returns: string }
      event_search_text: { Args: { p_payload: Json }; Returns: string }
      event_type_allowed: { Args: { p_type: string }; Returns: boolean }
      has_family_role: {
        Args: { allowed: string[]; target_family: string }
        Returns: boolean
      }
      ingest_events_for_device: {
        Args: { p_batch: Json; p_device: string }
        Returns: Json
      }
      is_family_member: { Args: { target_family: string }; Returns: boolean }
      job_check_device_heartbeats_v1: { Args: never; Returns: Json }
      job_check_job_liveness_v1: { Args: never; Returns: Json }
      job_expire_commands: { Args: never; Returns: number }
      job_explainable_alerts_v1: { Args: never; Returns: Json }
      job_flush_push_v1: { Args: never; Returns: Json }
      job_offload_excess_v1: { Args: { p_keep?: number; p_limit?: number }; Returns: Json }
      job_offload_expired_v1: { Args: { p_limit?: number }; Returns: Json }
      job_push_due_v1: { Args: never; Returns: Json }
      job_push_outcome_v1: {
        Args: { p_detail?: string; p_device: string; p_ok: boolean }
        Returns: Json
      }
      job_retention_v1: { Args: never; Returns: Json }
      job_rollup_daily_summaries_v1: {
        Args: { p_days?: number }
        Returns: Json
      }
      job_run_record: {
        Args: { p_error?: string; p_job: string; p_ok: boolean; p_result?: Json }
        Returns: undefined
      }
      job_run_v1: { Args: { p_job: string }; Returns: Json }
      job_set_event_embedding_v1: {
        Args: { p_embedding: string; p_event_row_id: string }
        Returns: boolean
      }
      job_shed_context_snapshots_v1: { Args: never; Returns: Json }
      job_storage_circuit_breaker_v1: { Args: { p_bytes?: number }; Returns: Json }
      job_unembedded_events_v1: { Args: { p_limit?: number }; Returns: Json }
      policy_capture_interval: {
        Args: {
          p_body: Json
          p_default: number
          p_key: string
          p_max: number
          p_min: number
        }
        Returns: number
      }
      policy_capture_issues: { Args: { p_body: Json }; Returns: Json }
      policy_capture_v1: { Args: { p_body: Json }; Returns: Json }
      policy_category_allowed: {
        Args: { p_category: string }
        Returns: boolean
      }
      policy_location_providers_v1: {
        Args: { p_body: Json }
        Returns: string[]
      }
      policy_pause_scope: { Args: { p_body: Json }; Returns: string }
      policy_pause_scope_allowed: {
        Args: { p_scope: string }
        Returns: boolean
      }
      raise_ops_alert: {
        Args: {
          p_dedupe_key: string
          p_evidence?: Json
          p_kind: string
          p_severity: string
        }
        Returns: string
      }
      require_family_role: {
        Args: { allowed: string[]; target_family: string }
        Returns: string
      }
      resolve_ops_alert: { Args: { p_dedupe_key: string }; Returns: number }
      rpc_accept_invite_v1: { Args: { p_token: string }; Returns: Json }
      rpc_ack_alert_v1: { Args: { p_alert: string }; Returns: Json }
      rpc_ack_command_v1: {
        Args: { p_command: string; p_rejection_code?: string; p_state: string }
        Returns: Json
      }
      rpc_ack_policy_v1: {
        Args: { p_reason_code?: string; p_result: string; p_revision: number }
        Returns: Json
      }
      rpc_activity_v1: {
        Args: { p_device: string; p_limit?: number }
        Returns: Json
      }
      rpc_app_digest_v1: {
        Args: { p_days?: number; p_device: string }
        Returns: Json
      }
      rpc_backup_key_v1: { Args: never; Returns: Json }
      rpc_block_app_v1: {
        Args: { p_device: string; p_package: string }
        Returns: Json
      }
      rpc_cancel_command_v1: { Args: { p_command: string }; Returns: Json }
      rpc_capture_policy_v1: { Args: { p_device: string }; Returns: Json }
      rpc_consume_restore_code_v1: {
        Args: { p_code: string; p_sha256?: string }
        Returns: Json
      }
      rpc_create_family_v1: { Args: { p_name: string }; Returns: Json }
      rpc_create_invite_v1: {
        Args: {
          p_email?: string
          p_family: string
          p_role?: string
          p_ttl_seconds?: number
        }
        Returns: Json
      }
      rpc_create_pairing_code_v1: {
        Args: { p_family: string; p_ttl_seconds?: number }
        Returns: Json
      }
      rpc_create_restore_code_v1: {
        Args: { p_device: string; p_family: string; p_minutes?: number }
        Returns: Json
      }
      rpc_device_apps_v1: { Args: { p_device: string }; Returns: Json }
      rpc_device_rhythm_v1: {
        Args: { p_days?: number; p_device: string }
        Returns: Json
      }
      rpc_device_stats_v1: {
        Args: { p_days?: number; p_device: string }
        Returns: Json
      }
      rpc_enroll_device_v1: {
        Args: {
          p_attestation_token?: string
          p_code: string
          p_install_id?: string
          p_key_fingerprint: string
          p_nickname: string
          p_public_key_pem: string
        }
        Returns: Json
      }
      rpc_family_daily_summaries_v1: {
        Args: { p_days?: number; p_family: string }
        Returns: Json
      }
      rpc_fetch_commands_v1: { Args: never; Returns: Json }
      rpc_fetch_policy_v1: { Args: never; Returns: Json }
      rpc_heartbeat_v1: { Args: { p_state?: Json }; Returns: Json }
      rpc_import_sneakernet_events_v1: {
        Args: { p_batch: Json; p_device: string }
        Returns: Json
      }
      rpc_ingest_events_v1: { Args: { p_batch: Json }; Returns: Json }
      rpc_ingest_usage_v1: { Args: { p_batch: Json }; Returns: Json }
      rpc_issue_command_v1: {
        Args: {
          p_device: string
          p_kind: string
          p_payload?: Json
          p_ttl_seconds?: number
        }
        Returns: Json
      }
      rpc_latest_context_snapshot_v1: { Args: { p_device: string }; Returns: Json }
      rpc_latest_location_v1: { Args: { p_device: string }; Returns: Json }
      rpc_list_invites_v1: { Args: { p_family: string }; Returns: Json }
      rpc_my_capture_policy_v1: { Args: never; Returns: Json }
      rpc_notification_digest_v1: {
        Args: { p_device: string; p_limit?: number }
        Returns: Json
      }
      rpc_policy_canonical_v1: {
        Args: { p_body: Json; p_device: string }
        Returns: Json
      }
      rpc_publish_policy_v1: {
        Args: {
          p_body: Json
          p_device: string
          p_expected_revision: number
          p_signature: string
          p_signing_key_id: string
        }
        Returns: Json
      }
      rpc_record_consent_v1: {
        Args: {
          p_category: string
          p_disclosure_version?: number
          p_enabled: boolean
          p_native_state?: string
          p_source?: string
        }
        Returns: Json
      }
      rpc_register_backup_v1: {
        Args: { p_sha256: string; p_size?: number }
        Returns: Json
      }
      rpc_register_push_v1: {
        Args: {
          p_auth?: string
          p_auth_secret?: string
          p_distributor: string
          p_endpoint: string
          p_p256dh?: string
        }
        Returns: Json
      }
      rpc_report_apps_v1: { Args: { p_apps: Json }; Returns: Json }
      rpc_report_comms_metadata_v1: {
        Args: { p_permission?: string; p_rows: Json }
        Returns: Json
      }
      rpc_report_context_snapshot_v1: { Args: { p_fields: Json }; Returns: Json }
      rpc_request_time_v1: {
        Args: { p_minutes?: number; p_note?: string; p_package: string }
        Returns: Json
      }
      rpc_resolve_time_request_v1: {
        Args: { p_approve: boolean; p_minutes?: number; p_request: string }
        Returns: Json
      }
      rpc_revoke_invite_v1: {
        Args: { p_family: string; p_invite: string }
        Returns: Json
      }
      rpc_search_events_v1: {
        Args: {
          p_device: string
          p_from?: string
          p_limit?: number
          p_offset?: number
          p_package?: string
          p_query?: string
          p_to?: string
          p_type?: string
        }
        Returns: Json
      }
      rpc_search_events_v2: {
        Args: {
          p_channel?: string
          p_device: string
          p_embedding?: string
          p_from?: string
          p_has_text?: boolean
          p_limit?: number
          p_mode?: string
          p_negate?: string[]
          p_offset?: number
          p_package?: string
          p_query?: string
          p_to?: string
          p_type?: string
        }
        Returns: Json
      }
      rpc_set_retention_v1: {
        Args: { p_days: number; p_device: string }
        Returns: Json
      }
      rpc_signing_key_v1: { Args: never; Returns: Json }
      rpc_sneakernet_policy_v1: { Args: { p_device: string }; Returns: Json }
      rpc_sync_v1: { Args: { p_envelope: Json }; Returns: Json }
      rpc_unblock_app_v1: {
        Args: { p_device: string; p_package: string }
        Returns: Json
      }
      rpc_unregister_push_v1: { Args: never; Returns: Json }
      rpc_update_device_info_v1: { Args: { p_info: Json }; Returns: Json }
      rpc_validate_policy_v1: {
        Args: { p_body: Json; p_device: string }
        Returns: Json
      }
      show_limit: { Args: never; Returns: number }
      show_trgm: { Args: { "": string }; Returns: string[] }
      verify_audit_chain: { Args: { p_family: string }; Returns: Json }
      verify_device_chain: { Args: { p_device: string }; Returns: Json }
    }
    Enums: {
      [_ in never]: never
    }
    CompositeTypes: {
      [_ in never]: never
    }
  }
}

type DatabaseWithoutInternals = Omit<Database, "__InternalSupabase">

type DefaultSchema = DatabaseWithoutInternals[Extract<keyof Database, "public">]

export type Tables<
  DefaultSchemaTableNameOrOptions extends
    | keyof (DefaultSchema["Tables"] & DefaultSchema["Views"])
    | { schema: keyof DatabaseWithoutInternals },
  TableName extends (DefaultSchemaTableNameOrOptions extends {
    schema: keyof DatabaseWithoutInternals
  }
    ? keyof (DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Tables"] &
        DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Views"])
    : never) = never,
> = DefaultSchemaTableNameOrOptions extends {
  schema: keyof DatabaseWithoutInternals
}
  ? (DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Tables"] &
      DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Views"])[TableName] extends {
      Row: infer R
    }
    ? R
    : never
  : DefaultSchemaTableNameOrOptions extends keyof (DefaultSchema["Tables"] &
        DefaultSchema["Views"])
    ? (DefaultSchema["Tables"] &
        DefaultSchema["Views"])[DefaultSchemaTableNameOrOptions] extends {
        Row: infer R
      }
      ? R
      : never
    : never

export type TablesInsert<
  DefaultSchemaTableNameOrOptions extends
    | keyof DefaultSchema["Tables"]
    | { schema: keyof DatabaseWithoutInternals },
  TableName extends (DefaultSchemaTableNameOrOptions extends {
    schema: keyof DatabaseWithoutInternals
  }
    ? keyof DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Tables"]
    : never) = never,
> = DefaultSchemaTableNameOrOptions extends {
  schema: keyof DatabaseWithoutInternals
}
  ? DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Tables"][TableName] extends {
      Insert: infer I
    }
    ? I
    : never
  : DefaultSchemaTableNameOrOptions extends keyof DefaultSchema["Tables"]
    ? DefaultSchema["Tables"][DefaultSchemaTableNameOrOptions] extends {
        Insert: infer I
      }
      ? I
      : never
    : never

export type TablesUpdate<
  DefaultSchemaTableNameOrOptions extends
    | keyof DefaultSchema["Tables"]
    | { schema: keyof DatabaseWithoutInternals },
  TableName extends (DefaultSchemaTableNameOrOptions extends {
    schema: keyof DatabaseWithoutInternals
  }
    ? keyof DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Tables"]
    : never) = never,
> = DefaultSchemaTableNameOrOptions extends {
  schema: keyof DatabaseWithoutInternals
}
  ? DatabaseWithoutInternals[DefaultSchemaTableNameOrOptions["schema"]]["Tables"][TableName] extends {
      Update: infer U
    }
    ? U
    : never
  : DefaultSchemaTableNameOrOptions extends keyof DefaultSchema["Tables"]
    ? DefaultSchema["Tables"][DefaultSchemaTableNameOrOptions] extends {
        Update: infer U
      }
      ? U
      : never
    : never

export type Enums<
  DefaultSchemaEnumNameOrOptions extends
    | keyof DefaultSchema["Enums"]
    | { schema: keyof DatabaseWithoutInternals },
  EnumName extends (DefaultSchemaEnumNameOrOptions extends {
    schema: keyof DatabaseWithoutInternals
  }
    ? keyof DatabaseWithoutInternals[DefaultSchemaEnumNameOrOptions["schema"]]["Enums"]
    : never) = never,
> = DefaultSchemaEnumNameOrOptions extends {
  schema: keyof DatabaseWithoutInternals
}
  ? DatabaseWithoutInternals[DefaultSchemaEnumNameOrOptions["schema"]]["Enums"][EnumName]
  : DefaultSchemaEnumNameOrOptions extends keyof DefaultSchema["Enums"]
    ? DefaultSchema["Enums"][DefaultSchemaEnumNameOrOptions]
    : never

export type CompositeTypes<
  PublicCompositeTypeNameOrOptions extends
    | keyof DefaultSchema["CompositeTypes"]
    | { schema: keyof DatabaseWithoutInternals },
  CompositeTypeName extends (PublicCompositeTypeNameOrOptions extends {
    schema: keyof DatabaseWithoutInternals
  }
    ? keyof DatabaseWithoutInternals[PublicCompositeTypeNameOrOptions["schema"]]["CompositeTypes"]
    : never) = never,
> = PublicCompositeTypeNameOrOptions extends {
  schema: keyof DatabaseWithoutInternals
}
  ? DatabaseWithoutInternals[PublicCompositeTypeNameOrOptions["schema"]]["CompositeTypes"][CompositeTypeName]
  : PublicCompositeTypeNameOrOptions extends keyof DefaultSchema["CompositeTypes"]
    ? DefaultSchema["CompositeTypes"][PublicCompositeTypeNameOrOptions]
    : never

export const Constants = {
  graphql_public: {
    Enums: {},
  },
  public: {
    Enums: {},
  },
} as const
