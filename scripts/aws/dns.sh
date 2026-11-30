#!/usr/bin/env bash
# Points api.<domain> (Cloudflare) at the ALB, or removes the record. The ALB gets a new AWS name each
# time it is created, so this runs on every deploy (no change if it already points there).
# Usage: dns.sh point | dns.sh delete
# Needs CLOUDFLARE_API_TOKEN, CLOUDFLARE_ZONE_ID, API_DOMAIN (e.g. api.orchestra-demo.dev).
set -euo pipefail

ACTION="${1:?usage: dns.sh point | dns.sh delete}"
CF="https://api.cloudflare.com/client/v4/zones/$CLOUDFLARE_ZONE_ID/dns_records"
AUTH="Authorization: Bearer $CLOUDFLARE_API_TOKEN"

record_id=$(curl -fsS -H "$AUTH" "$CF?type=CNAME&name=$API_DOMAIN" | jq -r '.result[0].id // empty')

if [ "$ACTION" = "delete" ]; then
  if [ -n "$record_id" ]; then
    curl -fsS -X DELETE -H "$AUTH" "$CF/$record_id" > /dev/null
  fi
  echo "removed $API_DOMAIN"
  exit 0
fi

alb=$(aws elbv2 describe-load-balancers --names orchestra-public \
  --query 'LoadBalancers[0].DNSName' --output text)
# proxied false = "DNS only": Cloudflare only answers the lookup; traffic goes straight to the ALB.
body=$(jq -n --arg name "$API_DOMAIN" --arg alb "$alb" \
  '{type: "CNAME", name: $name, content: $alb, ttl: 60, proxied: false}')

if [ -n "$record_id" ]; then
  curl -fsS -X PUT -H "$AUTH" -H 'Content-Type: application/json' -d "$body" "$CF/$record_id" > /dev/null
else
  curl -fsS -X POST -H "$AUTH" -H 'Content-Type: application/json' -d "$body" "$CF" > /dev/null
fi
echo "$API_DOMAIN -> $alb"
